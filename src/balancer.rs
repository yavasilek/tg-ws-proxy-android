use once_cell::sync::Lazy;
use parking_lot::RwLock;
use rand::seq::SliceRandom;
use std::collections::HashMap;

// Порт proxy/balancer.py::_Balancer.
pub struct Balancer {
    domains: Vec<String>,
    dc_to_domain: HashMap<i32, String>,
    media_cursor: HashMap<i32, usize>,
    h2_domain: HashMap<i32, String>,
}

pub static BALANCER: Lazy<RwLock<Balancer>> = Lazy::new(|| RwLock::new(Balancer::new()));

impl Balancer {
    pub fn new() -> Self {
        Self {
            domains: Vec::new(),
            dc_to_domain: HashMap::new(),
            media_cursor: HashMap::new(),
            h2_domain: HashMap::new(),
        }
    }

    pub fn update_domains_list(&mut self, domains_list: &[String]) {
        // Оригинал: if Counter(self.domains) == Counter(domains_list): return.
        // Отсортированное сравнение эквивалентно сравнению мультимножеств.
        let mut current_sorted = self.domains.clone();
        current_sorted.sort();
        let mut new_sorted = domains_list.to_vec();
        new_sorted.sort();

        if current_sorted == new_sorted {
            return;
        }

        if domains_list.is_empty() {
            return;
        }

        self.domains = domains_list.to_vec();
        let mut rng = rand::thread_rng();

        self.dc_to_domain.clear();
        self.media_cursor.clear();
        self.h2_domain.clear();
        for dc_id in [1, 2, 3, 4, 5, 203] {
            if let Some(domain) = self.domains.choose(&mut rng) {
                self.dc_to_domain.insert(dc_id, domain.clone());
            }
        }
    }

    pub fn update_domain_for_dc(&mut self, dc_id: i32, domain: &str) -> bool {
        if self.dc_to_domain.get(&dc_id).map(|s| s.as_str()) == Some(domain) {
            return false;
        }
        self.dc_to_domain.insert(dc_id, domain.to_string());
        true
    }

    pub fn get_domains_for_dc(&self, dc_id: i32) -> Vec<String> {
        self.preferred_first(self.dc_to_domain.get(&dc_id))
    }

    // Keep multiplexed H2 connections reusable without moving ordinary chat traffic.
    pub(crate) fn h2_domains(&self, dc: i32) -> Vec<String> {
        self.preferred_first(
            self.h2_domain
                .get(&dc)
                .or_else(|| self.dc_to_domain.get(&dc)),
        )
    }

    pub(crate) fn remember_h2(&mut self, dc: i32, domain: &str) {
        if self.domains.iter().any(|base| base == domain) {
            self.h2_domain.insert(dc, domain.to_owned());
        }
    }

    pub(crate) fn media_domains(&mut self, dc: i32, healthy: impl Fn(&str) -> bool) -> Vec<String> {
        let (mut ready, paused): (Vec<_>, Vec<_>) =
            self.domains.iter().cloned().partition(|base| healthy(base));
        if ready.len() > 1 {
            let cursor = self.media_cursor.entry(dc).or_default();
            let start = *cursor % ready.len();
            ready.rotate_left(start);
            *cursor = start + 1;
        }
        // The dialer rechecks pauses and may need the full list for exhaustion recovery.
        ready.extend(paused);
        ready
    }

    fn preferred_first(&self, preferred: Option<&String>) -> Vec<String> {
        let mut result = Vec::new();
        if let Some(d) = preferred {
            result.push(d.clone());
        }

        let mut shuffled = self.domains.clone();
        let mut rng = rand::thread_rng();
        shuffled.shuffle(&mut rng);

        for d in shuffled {
            if Some(&d) != preferred {
                result.push(d);
            }
        }

        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn concurrent_media_clients_share_first_choices_evenly() {
        let mut pool = Balancer::new();
        pool.update_domains_list(&["a".into(), "b".into(), "c".into(), "paused".into()]);
        let pool = RwLock::new(pool);
        let mut winners = std::thread::scope(|scope| {
            let clients: Vec<_> = (0..12)
                .map(|_| {
                    scope.spawn(|| {
                        pool.write()
                            .media_domains(2, |name| name != "paused")
                            .remove(0)
                    })
                })
                .collect();
            clients
                .into_iter()
                .map(|client| client.join().unwrap())
                .collect::<Vec<_>>()
        });
        winners.sort_unstable();
        assert_eq!(
            winners,
            ["a", "a", "a", "a", "b", "b", "b", "b", "c", "c", "c", "c"]
        );
    }

    #[test]
    fn media_rotates_ready_hosts_per_dc_without_moving_chat_or_h2() {
        let mut pool = Balancer::new();
        assert!(pool.media_domains(2, |_| true).is_empty());
        pool.update_domains_list(&["a".into(), "b".into(), "c".into()]);
        pool.update_domain_for_dc(2, "b");
        pool.remember_h2(2, "c");
        for (dc, first) in [(2, "a"), (4, "a"), (2, "c"), (2, "a")] {
            let order = pool.media_domains(dc, |base| base != "b");
            assert_eq!(order[0], first);
            assert_eq!(order[2], "b");
        }
        assert_eq!(pool.get_domains_for_dc(2)[0], "b");
        assert_eq!(pool.h2_domains(2)[0], "c");
        assert_eq!(pool.media_domains(2, |_| false), ["a", "b", "c"]);
        pool.update_domains_list(&["d".into()]);
        pool.remember_h2(2, "c");
        assert_eq!(pool.h2_domains(2), ["d"]);
        assert_eq!(pool.media_domains(2, |_| true), ["d"]);
    }
}
