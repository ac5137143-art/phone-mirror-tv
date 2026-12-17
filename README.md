# phone-mirror-tv

Зеркало экрана телефона на Android-приставку **по USB-кабелю**, в виде **плавающего окна поверх других приложений**, с управлением мышью и возможностью погасить экран телефона.

Телефон и приставку связывает обычный adb: приставка работает USB-хостом, телефон — adb-устройством. Видео кодирует штатный **scrcpy-server** (никаких приложений на телефоне не устанавливается), декодирует аппаратный H.264 на приставке, поэтому CPU почти не занят.

## Как это работает

```
телефон --USB--> приставка
                   |  Rust-ядро (libpmirror_core.so)
                   |    adb-клиент к 127.0.0.1:5037 (adb-сервер от root)
                   |    push scrcpy-server.jar -> /data/local/tmp
                   |    adb forward tcp:27183 localabstract:scrcpy_<scid>
                   |    shell: app_process ... com.genymobile.scrcpy.Server 5.1 ...
                   |    -> два fd: видео и управление
                   |  Kotlin
                   |    MediaCodec (аппаратный H.264) -> SurfaceView в overlay-окне
                   |    касания окна -> INJECT_TOUCH в телефон, кнопки -> key/power/text
```

## Требования

- Приставка: Android, **armeabi-v7a**, root (нужен для adb-сервера над USB и для разрешения overlay).
- Termux с пакетом `android-tools` (бинарник `adb`) — если adb-сервер ещё не запущен, приложение поднимет его как `su 0 ... adb start-server`.
- Телефон: включена «Отладка по USB», ключ приставки разрешён.

## Установка

APK берётся из последнего прогона CI: раздел **Releases** → тег `latest` → `phone-mirror.apk`.

```sh
# на приставке (Termux)
curl -L -o /sdcard/Download/phone-mirror.apk \
  https://github.com/ac5137143-art/phone-mirror-tv/releases/download/latest/phone-mirror.apk
su 0 sh -c 'PATH=/system/bin:$PATH pm install -r /sdcard/Download/phone-mirror.apk'
```

Разрешение «Поверх других приложений» в прошивке отсутствует, поэтому выдаём его от root (кнопка в приложении делает то же самое):

```sh
su 0 sh -c 'PATH=/system/bin:$PATH appops set dev.pmirror SYSTEM_ALERT_WINDOW allow'
```

## Управление в окне

- головка окна — перетаскивание, уголок ◢ — изменение размера;
- клик/протяжка по картинке — тап/свайп на телефоне;
- ⛶ — во весь экран / вернуть размер;
- ⏻ — погасить/включить экран телефона (зеркало продолжает идти);
- ✕ — закрыть окно.

## Ограничения

- **FLAG_SECURE не обойти**: экран блокировки, банки, ввод паролей, DRM-видео в зеркале будут чёрными. Лечится только root'ом на самом телефоне (Magisk + LSPosed «Enable Screenshot»).
- HDMI/USB-C video out у бюджетных Realme нет вообще (USB 2.0 без DP Alt Mode) — кабель работает только как adb.
- Порт USB-хоста приставки даёт мало тока: телефон при работе медленно разряжается.

## Сборка

CI: `.github/workflows/build.yml` (Rust `armv7-linux-androideabi` + AGP, подпись ключом из `keystore/dev.jks.b64`, публикация в Release `latest`).
Локально: `gradle :app:assembleRelease` (нужны Android SDK, NDK и `cargo-ndk`).
