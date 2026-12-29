# Сборка и публикация релизов

Проект — нативный Android (Kotlin + Jetpack Compose + Rust), **не Flutter**: `pubspec.yaml`
и `flutter build` не используются. Сборка — Gradle из каталога `android/`.

## Debug-сборка

```sh
cd android
./gradlew :app:assembleDebug
# APK: android/app/build/outputs/apk/debug/app-debug.apk (подписан ~/.android/debug.keystore)
```

## Release-сборка и подпись

Ключ подписи и пароли хранятся **вне репозитория**:

- `~/.android/ultralight-release.jks` — keystore (PKCS12, RSA 4096, alias `ultralight`,
  срок действия до 2054 г.);
- `~/.android/ultralight-release.properties` (`chmod 600`) — путь к keystore, пароли и alias.

`android/app/build.gradle.kts` читает этот файл при сборке; если файла нет, release-сборка
получается неподписанной. Путь можно переопределить через
`-Pultralight.releaseSigningProperties=/path/to/file` или задать параметры переменными
окружения `ULTRALIGHT_RELEASE_STORE_FILE`, `ULTRALIGHT_RELEASE_STORE_PASSWORD`,
`ULTRALIGHT_RELEASE_KEY_ALIAS`, `ULTRALIGHT_RELEASE_KEY_PASSWORD` (удобно для CI).

> **Важно:** сделать резервную копию keystore и паролей в надёжном месте (менеджер паролей /
> офлайн-носитель). Без них невозможно выпускать обновления, устанавливаемые поверх
> существующих сборок. В репозиторий и логи эти файлы не коммитить.

```sh
cd android
./gradlew :app:assembleRelease
# APK: android/app/build/outputs/apk/release/app-release.apk (подписан release-ключом)
$ANDROID_HOME/build-tools/36.0.0/apksigner verify --print-certs \
  app/build/outputs/apk/release/app-release.apk
```

`apksigner` должен показать `CN=Ultralight Maps, OU=Android, O=reddragondisciple, C=RU` и
SHA-256 сертификата `1951f8bc945b2b5a3ef71a43b135bf2fcba48adec1f50c8374754fbe9e45de9d`.
APK только для `arm64-v8a`, поэтому `--split-per-abi` не нужен.

## Публикация релиза на GitHub

`gh` установлен в `~/.local/bin/gh` и авторизован под `reddragondisciple`; git-remote
работает по SSH (`git@github.com:reddragondisciple/ultralight-maps.git`).

```sh
cd /home/alaric/ultralightMaps
export PATH="$HOME/.local/bin:$PATH"
VERSION=0.2.0
git tag -a "v$VERSION" -m "Ultralight Maps v$VERSION"
git push origin "v$VERSION"
# Имя ассета на GitHub берётся из имени файла (path#label меняет только label),
# поэтому копируем APK под нужным именем.
cp android/app/build/outputs/apk/release/app-release.apk "/tmp/ultralight-maps-$VERSION.apk"
gh release create "v$VERSION" "/tmp/ultralight-maps-$VERSION.apk" \
  --title "v$VERSION — Ultralight Maps" \
  --notes-file release-notes.md
```

Для файла заметок релиза указать SHA-256 APK
(`sha256sum android/app/build/outputs/apk/release/app-release.apk`) и основные изменения.

## Статус v0.1.0

Опубликованный релиз `v0.1.0` (коммит `5e2c3d3`) был подписан отладочным ключом
(`CN=Android Debug`) до того, как завели release-keystore. Следующие релизы подписываются
новым ключом; приложение, установленное из v0.1.0, перед установкой новой сборки нужно
удалить (подписи не совпадают). При необходимости ассет v0.1.0 можно перевыложить
пересобранным с новым ключом.

## Статус v0.2.0

- `versionCode = 2`, `versionName = "0.2.0"`.
- Release-сборка подписана release-ключом `CN=Ultralight Maps, OU=Android,
  O=reddragondisciple, C=RU` (не отладочным, как v0.1.0).
- Из-за смены подписи установка v0.2.0 поверх v0.1.0 невозможна — нужно удалить старую
  версию (данные приложения при этом удаляются).
- Ассет: `ultralight-maps-0.2.0.apk`, SHA-256 и размер указаны в описании релиза.
