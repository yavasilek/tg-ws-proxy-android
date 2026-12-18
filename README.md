# Поддерживаемый Android-форк на Rust

Перенос сетевых изменений Flowseal 1.12.0 в Android 1.3.6.
Android 5+ для 32-битной ARM-сборки, Android 7+ для arm64. Python в APK отсутствует.
Список перенесённых изменений и порядок обновления: [UPSTREAM.md](UPSTREAM.md).

Добавлены HTTP/2 для медиатрафика, актуальный Fake TLS и настройки ядра. Исправлены
пулы соединений, TLS-проверка, backoff и остановка фоновых задач. Автообновление
смотрит релизы [этого форка](https://github.com/yavasilek/tg-ws-proxy-android/releases).
Приложение устанавливается отдельно от оригинального Android-форка.

## Безопасность с версии 1.3.13

Сертификат TLS должен соответствовать целевому домену даже при альтернативном SNI.
Список ретрансляторов поставляется в подписанном APK. Свои домены можно задать вручную.
На новой установке резервный порт 80 отключён. На нём нет внешней защиты TLS,
хотя шифрование MTProto сохраняется. При обновлении остаётся прежний выбор.
Новые резервные копии исключают файл с секретом прокси. Это не удаляет старые копии.

Для проверки подписанного универсального APK перед публикацией из корня проекта
выполните `python tools/check_release.py APK BUILD_TOOLS REVISION VERSION CODE --strip LLVM_STRIP`.
Передайте полный SHA коммита, версию без v, versionCode и путь к llvm-strip из NDK.
Проверка сравнивает ARM-библиотеки с локальной сборкой Cargo и требует сертификат
этого форка. Случайный локальный ключ отладочной сборки не подойдёт.

## Сборка и проверка

Нужны Rust stable, JDK 21, Android SDK 36 и NDK 28.2.13676358.
Windows также требует Visual Studio C++ Build Tools или LLVM-MinGW.
При использовании LLVM-MinGW установите также `stable-x86_64-pc-windows-gnu`
через `rustup toolchain install stable-x86_64-pc-windows-gnu`.

```powershell
rustup target add aarch64-linux-android armv7-linux-androideabi
.\tools\build-native.ps1
.\gradlew.bat :app:assembleArm64Debug :app:assembleArm32Debug :app:assembleUniversalDebug
cargo test --locked --lib
```

Библиотеки `jniLibs` собираются из исходников. На Linux сборка полностью описана в
[GitHub Actions](.github/workflows/android.yml). POSIX-обёртка `gradlew` включена.
Если JBR на Windows сообщает `Unable to establish loopback connection`, задайте
`JAVA_TOOL_OPTIONS=-Djdk.net.unixdomain.tmpdir=C:/Windows/Temp` для текущего процесса.

Для instrumentation на x86_64-эмуляторе добавьте цель `x86_64-linux-android`,
соберите её через `tools/build-native.ps1 -Targets x86_64-linux-android` и запустите
`gradlew.bat :app:connectedEmulatorDebugAndroidTest`.

Отладочные сборки получают суффикс пакета `.debug`. Если есть отдельное
хранилище `~/.android/tgws-dev.keystore`, используется оно. Gradle создаёт
неподписанный Release. Параметр `developmentSigning` больше не используется.

### Подпись обновлений

На рабочей станции выпуска после `:app:assembleUniversalRelease` запустите
`tools/sign-release.ps1 -Version VERSION -Code CODE -OutputDirectory DIR`
из корня репозитория. Нужны JDK 21, Python, Build Tools 36.0.0, NDK 28.2.13676358
и локально подготовленные хранилища с паролями под защитой Windows DPAPI.
Сценарий проверяет подписи, код версии, ревизию и обе библиотеки ARM.
Приватные ключи и их резервные копии храните вне Git и CI.

Версия 1.3.14 (144) использует исходный сертификат. С версии 1.3.15 (145)
Android 13+ получает производственную подпись v3.1 с доказательством перехода.
Android 5–12L получает исходную подпись из того же APK. При каждом последующем
выпуске сохраняйте оба ключа, ту же историю и порог API 33. Для исправления
неудачного релиза увеличивайте версию и подписывайте исправление той же схемой.
Возврат к одному исходному ключу блокируется на устройствах после ротации.

Исходное описание Android-проекта и авторство сохранены ниже.

---

<div align="center">
  
  # Telegram WS Proxy Android
<br>
  <img src="https://img.shields.io/badge/Android-SDK_24--36-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android SDK">
  <img src="https://img.shields.io/badge/Rust-stable-000000?style=for-the-badge&logo=rust&logoColor=white" alt="Rust Version">
  <img src="https://img.shields.io/badge/Kotlin-Native-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin">
  <a href="https://github.com/yavasilek/tg-ws-proxy-android/stargazers">
    <img src="https://img.shields.io/github/stars/yavasilek/tg-ws-proxy-android?style=for-the-badge&logo=github&color=ffca28&labelColor=24292e" alt="Stars">
  </a>
</div>
<br>

**TG WS Proxy Android** - это локальный **MTProto-прокси** для Telegram на Android. Приложение помогает частично решать проблемы и в ряде сценариев ускоряет работу мессенджера, перенаправляя трафик через защищённые CloudFlare WebSocket-соединения или напрямую к датацентрам Telegram.

---

<img width="972" height="696" alt="MyCollages (5)" src="https://github.com/user-attachments/assets/7c9b9f2a-fc60-4aee-b93d-db950e24555c" />

## Возможности Android-версии

- **Современный UI/UX:** приложение полностью адаптировано под актуальный Android-интерфейс на базе Material 3 и Jetpack Compose. Основные действия доступны быстро и без перегруженных экранов.
- **Интеграция с Telegram:** кнопка **«Применить в Telegram»** автоматически передаёт прокси в совместимые клиенты через `tg://proxy` (AyuGram, Plus Messenger, NekoGram и другие).
- **Фоновый режим:** используется `Foreground Service`, уведомление о работе сервиса и дополнительная логика удержания соединения, чтобы Android не выгружал прокси слишком агрессивно.
- **Лог-вьюер:** встроенный просмотр событий в реальном времени помогает быстро понять, что происходит с подключением, маршрутом и пулом соединений.
- **Темы и палитры:** поддерживаются Dynamic Colors на Android 12+, а также встроенные палитры для более старых устройств.
- **Обновления внутри приложения:** приложение автоматически проверяет GitHub Releases, в том числе в фоне. Интервал по умолчанию — 12 часов. Уведомление о новой версии открывает окно обновления. Приложение скачивает универсальный APK и проверяет его контрольную сумму, версию и подпись. Установку подтверждает Android. При первом обновлении может потребоваться разрешить установку из этого приложения.
- **Раздел «Информация»:** внутри приложения есть расширенная справка по настройкам, особенностям CloudFlare, пулу WS-соединений и ручной конфигурации датацентров.

---

## Как это работает

```text
Telegram Android → Локальный MTProto (по умолчанию 127.0.0.1:1443) → TG WS Proxy → WSS (через CloudFlare или напрямую) → Telegram DC
```

1. Приложение поднимает локальный MTProto-прокси средствами нативного движка на языке **Rust**.
2. Перехватывает подключения Telegram через локальный порт и сгенерированный секретный ключ.
3. Извлекает `DC ID` из исходного пакета и устанавливает защищённое WebSocket (`TLS`) соединение с нужным датацентром, при необходимости проксируя трафик через CloudFlare.
4. Использует пул соединений, keepalive-механику и fallback-сценарии для более устойчивой работы в реальных сетевых условиях.

## Быстрый старт

1. Скачайте универсальный APK из [последнего релиза](https://github.com/yavasilek/tg-ws-proxy-android/releases/latest).
2. Установите приложение на ваш Android-смартфон.
3. Откройте **TG WS Proxy Android**.
4. Ознакомьтесь со справкой внутри приложения.
5. Нажмите **«Запустить прокси»** - появится уведомление о работе в фоновом режиме.
6. Нажмите **«Применить в Telegram»** - откроется Telegram-клиент, где останется только подтвердить подключение.

---

# 🎦 Видео гайд по установке и использованию

<div align="center">

<img width="1376" height="768" alt="578516258-6b2df494-de8d-44a2-a281-389fc7551a7c" src="https://github.com/user-attachments/assets/ed1449d4-0a14-4b46-8f35-b787bdee3e32" />

<br><br>

[**Смотреть на YouTube**](https://youtu.be/RP4RwyEHpwc) | [**Смотреть в Telegram**](https://t.me/avencoreschat/506796)

</div>

---


* **Краши и проблемы с установкой:** если у вас возникают сбои, вылеты или ошибки при установке, пожалуйста, сохраняйте отчёты и ссылки на них. Также ознакомьтесь с блоком `NOTE` ниже и поднимайте полноценные `issue` с полезной технической информацией.


> [!NOTE]
> ### Отчёты об ошибках
> Приложение адаптировано под мобильные сети, однако проблемы с фоновой работой всё ещё возможны из-за системных ограничений или сети.
>
> Если у вас возникла проблема, сбой или вопрос, пожалуйста, нажмите кнопку **«Собрать отчёт»** внутри приложения и приложите полученные данные к вашему `issue`. Мелкие ошибки в логах при нормально работающем прокси можно игнорировать.

---

## Лицензия

Этот форк распространяется под лицензией **GPLv3**. Оригинальный код `tg-ws-proxy` от [Flowseal](https://github.com/Flowseal) доступен под лицензией **MIT**.
