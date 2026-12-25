# Дьяк

Локальная русская диктовка для Linux, Windows и Android на базе GigaAM v3.
Распознавание выполняется локально; модель скачивается отдельно при установке
или первом запуске Android-приложения.

## Структура

- `common/` — общая Rust-реализация Linux/Windows;
- `linux/` — Linux-сборка и скрипт сборки;
- `windows/` — Windows-сборка;
- `android/` — Android-приложение и скрипт сборки.

## Сборка

Для Linux с установкой трея, модели и автозапуска:

```bash
chmod u+x common/scripts/install.sh common/scripts/bootstrap-model.sh
bash common/scripts/install.sh
```

Для Android:

```bash
bash android/build.sh
```

В GitHub Release загружаются четыре сборки: обычный Linux-бинарник `linux/dyak`,
`Dyak-0.3.5-linux-x86_64.AppImage`, `Dyak-0.3.5-windows-x86_64.exe` и
`Dyak-0.3.5-android.apk`. ONNX-модель Android скачивает при первом запуске и
затем использует без сети.

Готовые Linux- и Windows-бинарники, если они присутствуют в каталоге, являются
локальными артефактами конкретной сборки; кэши компиляции в репозиторий не входят.
