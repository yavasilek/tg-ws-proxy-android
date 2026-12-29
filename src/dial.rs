//! Demand-only dialing. Dropping the caller drops all unfinished sockets.
use std::future::{poll_fn, Future};
use std::io;
use std::net::{IpAddr, SocketAddr};
use std::task::Poll;
use std::time::Duration;
use tokio::net::{lookup_host, TcpStream};

/// Use one connection on the fast path. Launch a second only after a delay,
/// or replace any failed attempt immediately. No detached tasks or periodic ticks.
pub(crate) async fn stagger<I, T, E, F, D>(
    targets: I,
    delay: Duration,
    mut dial: D,
) -> Option<Result<T, E>>
where
    I: IntoIterator,
    D: FnMut(I::Item) -> F,
    F: Future<Output = Result<T, E>>,
{
    let mut targets = targets.into_iter().peekable();
    let mut pending = Vec::with_capacity(2);
    pending.push(Box::pin(dial(targets.next()?)));
    loop {
        let can_add = pending.len() < 2 && targets.peek().is_some();
        let finished = poll_fn(|cx| {
            for (index, future) in pending.iter_mut().enumerate() {
                if let Poll::Ready(result) = future.as_mut().poll(cx) {
                    return Poll::Ready((index, result));
                }
            }
            Poll::Pending
        });
        tokio::select! {
            biased;
            (index, result) = finished => {
                drop(pending.swap_remove(index));
                if result.is_ok() || (pending.is_empty() && targets.peek().is_none()) {
                    return Some(result);
                }
                if let Some(next) = targets.next() {
                    pending.push(Box::pin(dial(next)));
                }
            }
            _ = tokio::time::sleep(delay), if can_add => {
                pending.push(Box::pin(dial(targets.next().unwrap())));
            }
        }
    }
}

fn interleave(iter: impl Iterator<Item = SocketAddr>) -> Vec<SocketAddr> {
    let mut addresses = Vec::new();
    for addr in iter {
        if !addresses.contains(&addr) {
            addresses.push(addr);
            if addresses.len() == 32 {
                break;
            }
        }
    }
    let first_v6 = addresses.first().is_some_and(SocketAddr::is_ipv6);
    let mut primary = addresses.iter().filter(|a| a.is_ipv6() == first_v6);
    let mut other = addresses.iter().filter(|a| a.is_ipv6() != first_v6);
    let mut result = Vec::with_capacity(addresses.len());
    while result.len() < addresses.len() {
        result.extend(primary.next().copied());
        result.extend(other.next().copied());
    }
    result
}

/// Outer deadlines cover DNS, TCP, TLS and upgrade as before. The hostname
/// for certificate validation is deliberately kept by the caller.
pub(crate) async fn connect(host: &str, port: u16) -> io::Result<TcpStream> {
    if let Ok(ip) = host.parse::<IpAddr>() {
        return TcpStream::connect(SocketAddr::new(ip, port)).await;
    }
    let addrs = interleave(lookup_host((host, port)).await?);
    if addrs.len() == 1 {
        return TcpStream::connect(addrs[0]).await;
    }
    stagger(addrs, Duration::from_millis(250), TcpStream::connect)
        .await
        .unwrap_or_else(|| Err(io::Error::new(io::ErrorKind::NotFound, "no dial addresses")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;
    use tokio::time::Instant;

    #[test]
    fn alternate_family_follows_first_even_after_duplicate_dns_answers() {
        let addresses: Vec<SocketAddr> = [
            "[::1]:1",
            "[::1]:1",
            "[::2]:1",
            "127.0.0.1:1",
            "127.0.0.2:1",
        ]
        .iter()
        .map(|s| s.parse().unwrap())
        .collect();
        assert_eq!(
            interleave(addresses.iter().copied()),
            [addresses[0], addresses[3], addresses[2], addresses[4]]
        );
        assert!(interleave(std::iter::empty()).is_empty());
    }

    #[tokio::test(start_paused = true)]
    async fn alternate_wins_on_schedule_and_loser_is_cancelled() {
        struct Active<'a>(&'a Cell<i32>);
        impl Drop for Active<'_> {
            fn drop(&mut self) {
                self.0.set(self.0.get() - 1);
            }
        }
        for interval in [250, 1000] {
            let live = Cell::new(0);
            let start = Instant::now();
            let delay = Duration::from_millis(interval);
            let winner = stagger(0..5, delay, |i| {
                let live = &live;
                async move {
                    live.set(live.get() + 1);
                    let _lease = Active(live);
                    assert!(live.get() <= 2);
                    if i == 0 {
                        std::future::pending::<()>().await;
                    }
                    Ok::<_, ()>(i)
                }
            })
            .await;
            assert_eq!(winner, Some(Ok(1)));
            assert_eq!(Instant::now() - start, delay);
            assert_eq!(live.get(), 0);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn immediate_success_and_failure_do_not_create_extra_work() {
        for win in [0, 1, 9] {
            let called = Cell::new(0);
            let started = Instant::now();
            let result = stagger(0..3, Duration::from_secs(1), |i| {
                called.set(called.get() + 1);
                std::future::ready(if i == win { Ok(i) } else { Err(i) })
            })
            .await;
            assert_eq!(result, Some(if win < 3 { Ok(win) } else { Err(2) }));
            assert_eq!(called.get(), (win + 1).min(3));
            assert_eq!(started, Instant::now());
        }
    }
}
