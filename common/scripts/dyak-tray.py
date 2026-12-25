#!/usr/bin/env python3
"""Small visible Linux tray controller for the Dyak background daemon."""

import os
import json
import signal
import subprocess
import sys
import fcntl
import difflib
import random
import re
from pathlib import Path

from PyQt6.QtCore import QMetaType, QProcess, QTimer, Qt
from PyQt6.QtDBus import QDBusArgument, QDBusConnection, QDBusInterface, QDBusMessage
from PyQt6.QtGui import QAction, QIcon
from PyQt6.QtWidgets import (
    QApplication,
    QCheckBox,
    QDialog,
    QLabel,
    QMenu,
    QMessageBox,
    QProgressBar,
    QPushButton,
    QSystemTrayIcon,
    QVBoxLayout,
)


BIN = Path.home() / ".local" / "bin" / "dyak"
LOG = Path.home() / ".local" / "share" / "dyak" / "tray-daemon.log"
CONFIG = Path.home() / ".config" / "dyak" / "settings.json"
ICON = Path.home() / ".local" / "share" / "icons" / "hicolor" / "256x256" / "apps" / "io.github.dyak.png"
LOCK_NAME = "dyak-tray.lock"
KDE_ACTION_ID = [
    "io.github.dyak.desktop",
    "_launch",
    "Дьяк — русская диктовка",
    "Дьяк — русская диктовка",
]

# The single, versioned calibration corpus used by the tray. It deliberately
# mixes stressed and unstressed vowels, consonant clusters, palatalized sounds,
# sibilants, and short function words instead of being a list of isolated
# syllables. The sentences are short enough to record comfortably and varied
# enough to expose pronunciation-specific substitutions.
CALIBRATION_PHRASES = (
    "Бабушка варит борщ в большой белой кастрюле.",
    "Витя вытер вымытый велосипед и вышел во двор.",
    "Громкий гусь гнал гусеницу к густой траве.",
    "Дядя Дима держит девять деревянных досок.",
    "Елена едет на электричке через еловый лес.",
    "Жёлтый жук жужжит возле железной изгороди.",
    "Зоя зажгла зелёную лампу в зимнем саду.",
    "Ира ищет иголку и изучает старый атлас.",
    "Коля купил киви, клюкву и кислый кефир.",
    "Лёша ловко ловит лёгкий мяч левой рукой.",
    "Маша моет маленькую медную миску.",
    "Нина нанизала на нитку новые бусины.",
    "Олег открыл окно и увидел облако.",
    "Пётр печёт пышные пироги с персиками.",
    "Рита режет редис и рыжую морковь.",
    "Саша сушит семь синих свитеров.",
    "Таня точит тонкий карандаш.",
    "Утром утка уронила узелок у улья.",
    "Федя фотографирует фиолетовый фикус.",
    "Храбрый хорёк хранит хлеб в хижине.",
    "Цапля целый час цедила воду из кувшина.",
    "Четыре чайки чистят чёрные чайники.",
    "Широкая шапка лежит в шкафу.",
    "Щенок щёлкает зубами и щекочет щёткой щёку.",
    "Эдик экономит энергию и выключает экран.",
    "Юра юрко юлит у южного склона.",
    "Яша ясно объясняет, ямка здесь или рядом.",
    "Съешь же ещё этих мягких французских булок, да выпей чаю.",
    "В тихом поле пашут плугом после дождя.",
    "На широкой площади звучит духовой оркестр.",
    "Мокрый щавель вырос у старого колодца.",
    "Пчела собирает пыльцу с белой акации.",
    "Звонкий колокольчик качается на ветру.",
    "Красная краска сохнет на картонной коробке.",
    "Семь маленьких мышей нашли сыр под крышей.",
    "Вежливый почтальон принёс свежую газету.",
    "Тёплый ветер быстро высушил мокрое пальто.",
    "Дождь прошёл, и в луже отражается радуга.",
    "Чай остыл, но сахар ещё не растворился.",
    "Вечером фонари освещают узкую улицу.",
    "Мягкая шерсть щекочет ладонь и шею.",
    "Старый трактор тянет тяжёлый прицеп.",
    "Повар смешал муку, масло, яйца и мёд.",
    "Рыба быстро скрылась в прозрачной воде.",
    "В коробке лежат ножницы, клей и цветная бумага.",
    "Пассажир проверил билет перед посадкой.",
    "У берега растут камыши, осока и ива.",
    "На заснеженной крыше блестит утренний иней.",
    "Глубокий колодец отдаёт прохладным эхом.",
    "Скорый поезд промчался мимо станции.",
    "В аптеке продают мазь, бинты и витамины.",
    "Новый проект требует точного расчёта.",
    "Собака спокойно спит возле тёплой печи.",
    "В шкафу нашли старый флажок и жёлтый шарф.",
    "Мальчик бережно поднял раненую птицу.",
    "Синие сумерки опустились на тихий посёлок.",
    "Кран капает, пока мастер меняет прокладку.",
    "Девочка нарисовала ёлку, яблоко и облако.",
    "Зимой дороги покрываются льдом и снегом.",
    "Острый нож лежит справа от доски.",
    "В саду созрели вишни, сливы и абрикосы.",
    "Ласточка свила гнездо под крышей сарая.",
    "Каждый участник должен говорить спокойно и чётко.",
    "Пожалуйста, повторите короткую фразу ещё раз.",
)

CALIBRATION_MIN_SAMPLES = 12
CALIBRATION_MAX_SAMPLES = 40


def normalize_calibration_text(text):
    text = text.casefold().replace("ё", "е")
    return " ".join(re.findall(r"[а-яa-z]+", text))


def calibration_words(text):
    return normalize_calibration_text(text).split()


def calibration_similarity(expected, recognized):
    expected_words = calibration_words(expected)
    recognized_words = calibration_words(recognized)
    if not expected_words:
        return 0.0
    return difflib.SequenceMatcher(None, expected_words, recognized_words).ratio()


KEY_NAMES = {
    Qt.Key.Key_Backspace: "Backspace",
    Qt.Key.Key_CapsLock: "CapsLock",
    Qt.Key.Key_Delete: "Delete",
    Qt.Key.Key_Down: "ArrowDown",
    Qt.Key.Key_End: "End",
    Qt.Key.Key_Enter: "Enter",
    Qt.Key.Key_Escape: "Escape",
    Qt.Key.Key_Home: "Home",
    Qt.Key.Key_Insert: "Insert",
    Qt.Key.Key_Left: "ArrowLeft",
    Qt.Key.Key_Launch8: "XF86Launch8",
    Qt.Key.Key_MediaNext: "MediaTrackNext",
    Qt.Key.Key_MediaPause: "MediaPause",
    Qt.Key.Key_MediaPlay: "MediaPlay",
    Qt.Key.Key_MediaPrevious: "MediaTrackPrevious",
    Qt.Key.Key_MediaStop: "MediaStop",
    Qt.Key.Key_MediaTogglePlayPause: "MediaPlayPause",
    Qt.Key.Key_PageDown: "PageDown",
    Qt.Key.Key_PageUp: "PageUp",
    Qt.Key.Key_Pause: "Pause",
    Qt.Key.Key_Print: "PrintScreen",
    Qt.Key.Key_Return: "Enter",
    Qt.Key.Key_Right: "ArrowRight",
    Qt.Key.Key_ScrollLock: "ScrollLock",
    Qt.Key.Key_Space: "Space",
    Qt.Key.Key_Tab: "Tab",
    Qt.Key.Key_Up: "ArrowUp",
    Qt.Key.Key_VolumeDown: "AudioVolumeDown",
    Qt.Key.Key_VolumeMute: "AudioVolumeMute",
    Qt.Key.Key_VolumeUp: "AudioVolumeUp",
}

NUMPAD_NAMES = {
    Qt.Key.Key_0: "Numpad0",
    Qt.Key.Key_1: "Numpad1",
    Qt.Key.Key_2: "Numpad2",
    Qt.Key.Key_3: "Numpad3",
    Qt.Key.Key_4: "Numpad4",
    Qt.Key.Key_5: "Numpad5",
    Qt.Key.Key_6: "Numpad6",
    Qt.Key.Key_7: "Numpad7",
    Qt.Key.Key_8: "Numpad8",
    Qt.Key.Key_9: "Numpad9",
    Qt.Key.Key_Asterisk: "NumpadMultiply",
    Qt.Key.Key_Enter: "NumpadEnter",
    Qt.Key.Key_Minus: "NumpadSubtract",
    Qt.Key.Key_Period: "NumpadDecimal",
    Qt.Key.Key_Plus: "NumpadAdd",
    Qt.Key.Key_Slash: "NumpadDivide",
}


MODIFIER_NAMES = (
    (Qt.KeyboardModifier.ControlModifier, "control"),
    (Qt.KeyboardModifier.ShiftModifier, "shift"),
    (Qt.KeyboardModifier.AltModifier, "alt"),
    (Qt.KeyboardModifier.MetaModifier, "super"),
)


def with_modifier(key, modifiers):
    """Return a global-hotkey trigger with zero or one held modifier."""
    active = [name for flag, name in MODIFIER_NAMES if modifiers & flag]
    if len(active) > 1:
        return None
    return f"{active[0]}+{key}" if active else key


def split_hotkey(hotkey):
    """Split the persisted one- or two-key trigger into modifier and key."""
    parts = hotkey.split("+", 1)
    if len(parts) == 2 and parts[0] in {name for _, name in MODIFIER_NAMES}:
        return parts[0], parts[1]
    return None, hotkey


def hotkey_from_event(event):
    """Return a global-hotkey name for a usable, non-modifier key event."""
    key = event.key()
    if event.modifiers() & Qt.KeyboardModifier.KeypadModifier:
        name = NUMPAD_NAMES.get(key)
        if name:
            return with_modifier(name, event.modifiers())

    for number in range(1, 25):
        if key == getattr(Qt.Key, f"Key_F{number}"):
            return with_modifier(f"F{number}", event.modifiers())

    name = KEY_NAMES.get(key)
    if name:
        return with_modifier(name, event.modifiers())

    text = event.text()
    if len(text) == 1 and text.isascii():
        if text.isalpha():
            return with_modifier(f"Key{text.upper()}", event.modifiers())
        if text.isdigit():
            return with_modifier(f"Digit{text}", event.modifiers())
        name = {
            "`": "Backquote",
            "\\": "Backslash",
            "[": "BracketLeft",
            "]": "BracketRight",
            ",": "Comma",
            "=": "Equal",
            "-": "Minus",
            ".": "Period",
            "'": "Quote",
            ";": "Semicolon",
            "/": "Slash",
        }.get(text)
        return with_modifier(name, event.modifiers()) if name else None
    return None


def is_kde_wayland():
    return bool(os.environ.get("WAYLAND_DISPLAY")) and "kde" in os.environ.get(
        "XDG_CURRENT_DESKTOP", ""
    ).lower()


def qt_key_for_hotkey(hotkey):
    modifier, base_key = split_hotkey(hotkey)
    modifier_code = next(
        (int(flag.value) for flag, name in MODIFIER_NAMES if name == modifier), 0
    )
    if base_key.startswith("F") and base_key[1:].isdigit():
        number = int(base_key[1:])
        if 1 <= number <= 24:
            return int(getattr(Qt.Key, f"Key_F{number}")) | modifier_code

    for key_code, name in KEY_NAMES.items():
        if name == base_key:
            return int(key_code) | modifier_code
    for key_code, name in NUMPAD_NAMES.items():
        if name == base_key:
            return int(key_code) | Qt.KeyboardModifier.KeypadModifier.value | modifier_code

    if base_key.startswith("Key") and len(base_key) == 4 and base_key[3].isalpha():
        return int(getattr(Qt.Key, f"Key_{base_key[3].upper()}")) | modifier_code
    if base_key.startswith("Digit") and len(base_key) == 6 and base_key[5].isdigit():
        return int(getattr(Qt.Key, f"Key_{base_key[5]}")) | modifier_code

    punctuation = {
        "Backquote": Qt.Key.Key_QuoteLeft,
        "Backslash": Qt.Key.Key_Backslash,
        "BracketLeft": Qt.Key.Key_BracketLeft,
        "BracketRight": Qt.Key.Key_BracketRight,
        "Comma": Qt.Key.Key_Comma,
        "Equal": Qt.Key.Key_Equal,
        "Minus": Qt.Key.Key_Minus,
        "Period": Qt.Key.Key_Period,
        "Quote": Qt.Key.Key_Apostrophe,
        "Semicolon": Qt.Key.Key_Semicolon,
        "Slash": Qt.Key.Key_Slash,
    }
    key_code = punctuation.get(base_key)
    return int(key_code) | modifier_code if key_code is not None else None


def hotkey_for_qt_key(key_code):
    modifier_mask = 0
    names = []
    for flag, name in MODIFIER_NAMES:
        code = int(flag.value)
        modifier_mask |= code
        if key_code & code:
            names.append(name)
    if len(names) > 1:
        return None
    keypad = bool(key_code & Qt.KeyboardModifier.KeypadModifier.value)
    base_code = key_code & ~(Qt.KeyboardModifier.KeypadModifier.value | modifier_mask)
    modifier = names[0] if names else None
    if keypad:
        for key, name in NUMPAD_NAMES.items():
            if int(key) == base_code:
                return f"{modifier}+{name}" if modifier else name
    for number in range(1, 25):
        if base_code == int(getattr(Qt.Key, f"Key_F{number}")):
            key = f"F{number}"
            return f"{modifier}+{key}" if modifier else key
    for key, name in KEY_NAMES.items():
        if int(key) == base_code:
            return f"{modifier}+{name}" if modifier else name
    return None


def dbus_string_list(values):
    return QDBusArgument(values, QMetaType.Type.QStringList.value)


def dbus_int_array(values):
    argument = QDBusArgument()
    argument.beginArray(QMetaType.Type.Int.value)
    for value in values:
        argument.add(value, QMetaType.Type.Int.value)
    argument.endArray()
    return argument


def kde_shortcut_interface():
    return QDBusInterface(
        "org.kde.kglobalaccel",
        "/kglobalaccel",
        "org.kde.KGlobalAccel",
        QDBusConnection.sessionBus(),
    )


def current_kde_hotkey():
    if not is_kde_wayland():
        return None
    interface = kde_shortcut_interface()
    if not interface.isValid():
        return None
    reply = interface.call("shortcut", dbus_string_list(KDE_ACTION_ID))
    if reply.type() == QDBusMessage.MessageType.ErrorMessage or not reply.arguments():
        return None
    keys = reply.arguments()[0]
    return hotkey_for_qt_key(keys[0]) if keys else None


def set_kde_hotkey(hotkey):
    """Replace Dyak's one KDE shortcut; an empty value releases the old key."""
    if not is_kde_wayland():
        return None
    key_code = qt_key_for_hotkey(hotkey) if hotkey else None
    if hotkey and key_code is None:
        return f"KDE не умеет назначить клавишу {hotkey}"
    interface = kde_shortcut_interface()
    if not interface.isValid():
        return "Служба глобальных клавиш KDE недоступна"
    reply = interface.call(
        "setForeignShortcut",
        dbus_string_list(KDE_ACTION_ID),
        dbus_int_array([] if key_code is None else [key_code]),
    )
    if reply.type() == QDBusMessage.MessageType.ErrorMessage:
        return reply.errorMessage() or "KDE не сохранила горячую клавишу"
    return None


def load_config():
    defaults = {
        "hotkey_enabled": True,
        "hotkey": "XF86Launch8",
        "autostart": True,
        "hide_window": False,
        "notifications": True,
    }
    try:
        defaults.update(json.loads(CONFIG.read_text(encoding="utf-8")))
    except (FileNotFoundError, ValueError, OSError):
        pass
    kde_hotkey = current_kde_hotkey()
    if kde_hotkey and defaults["hotkey"] != kde_hotkey:
        defaults["hotkey"] = kde_hotkey
        save_config(defaults)
    return defaults


def save_config(config):
    CONFIG.parent.mkdir(parents=True, exist_ok=True)
    CONFIG.write_text(json.dumps(config, ensure_ascii=False, indent=2), encoding="utf-8")


def acquire_single_instance_lock():
    """Keep an advisory lock open for the lifetime of the tray process.

    The lock itself may remain after a crash, but the operating system releases
    the flock with the dead process, so it never blocks a later launch.
    """
    runtime = Path(os.environ.get("XDG_RUNTIME_DIR", f"/tmp/dyak-{os.getuid()}"))
    runtime.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock = open(runtime / LOCK_NAME, "a+", encoding="utf-8")
    try:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        lock.close()
        return None
    lock.seek(0)
    lock.truncate()
    lock.write(str(os.getpid()))
    lock.flush()
    return lock


def open_settings_in_running_instance():
    runtime = Path(os.environ.get("XDG_RUNTIME_DIR", f"/tmp/dyak-{os.getuid()}"))
    try:
        pid = int((runtime / LOCK_NAME).read_text(encoding="utf-8").strip())
        os.kill(pid, signal.SIGUSR1)
    except (OSError, ValueError):
        return 1
    return 0


class SettingsDialog(QDialog):
    def __init__(self, controller):
        super().__init__()
        self.controller = controller
        self.awaiting_key = False
        self.setWindowTitle("Дьяк — локальная диктовка")
        self.setMinimumWidth(470)
        self.setWindowFlag(Qt.WindowType.WindowContextHelpButtonHint, False)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(24, 22, 24, 22)
        layout.setSpacing(14)

        self.hotkey = QCheckBox("Настроить кнопку для диктовки")
        self.autostart = QCheckBox("Запускать автоматически при включении компьютера")
        self.hide_window = QCheckBox("Не показывать окно в дальнейшем")
        self.notifications = QCheckBox("Показывать всплывающие уведомления")
        self.calibration = QPushButton("Калибровать голос…")
        self.status = QLabel(f"Кнопка диктовки: {controller.config['hotkey']}")
        self.status.setWordWrap(True)
        self.version = QLabel(application_version())

        self.hotkey.setChecked(controller.config["hotkey_enabled"])
        self.autostart.setChecked(controller.config["autostart"])
        self.hide_window.setChecked(controller.config["hide_window"])
        self.notifications.setChecked(controller.config["notifications"])
        for widget in (
            self.hotkey,
            self.autostart,
            self.hide_window,
            self.notifications,
            self.calibration,
            self.status,
            self.version,
        ):
            layout.addWidget(widget)

        self.hotkey.toggled.connect(controller.set_hotkey_enabled)
        self.autostart.toggled.connect(controller.set_autostart)
        self.hide_window.toggled.connect(controller.set_hide_window)
        self.notifications.toggled.connect(controller.set_notifications)
        self.calibration.clicked.connect(controller.start_calibration)
    def closeEvent(self, event):
        event.ignore()
        self.hide()

    def keyPressEvent(self, event):
        if self.awaiting_key:
            hotkey = hotkey_from_event(event)
            if hotkey:
                self.awaiting_key = False
                self.controller.set_hotkey(hotkey)
                return
            self.status.setText(
                "Не удалось распознать клавишу; нажмите другую"
            )
            return
        super().keyPressEvent(event)


def application_version():
    try:
        result = subprocess.run(
            [str(BIN), "--version"], text=True, capture_output=True, timeout=2
        )
        parts = result.stdout.strip().split()
        if result.returncode == 0 and parts:
            return f"Версия: {parts[-1]}"
    except (OSError, subprocess.SubprocessError):
        pass
    return "Версия: недоступна"


class CalibrationDialog(QDialog):
    def __init__(self, controller):
        super().__init__(controller.settings)
        self.controller = controller
        self.setWindowTitle("Дьяк — калибровка голоса")
        self.setMinimumWidth(560)
        self.setModal(False)
        self.setWindowFlag(Qt.WindowType.WindowContextHelpButtonHint, False)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(24, 22, 24, 22)
        layout.setSpacing(14)

        intro = QLabel(
            "Произносите показанные фразы естественно. "
            "Нажмите выбранную кнопку, скажите фразу и нажмите кнопку ещё раз."
        )
        intro.setWordWrap(True)
        layout.addWidget(intro)

        self.phrase = QLabel()
        self.phrase.setWordWrap(True)
        self.phrase.setStyleSheet("font-size: 18px; font-weight: 600;")
        layout.addWidget(self.phrase)

        self.progress = QProgressBar()
        self.progress.setRange(0, CALIBRATION_MAX_SAMPLES)
        layout.addWidget(self.progress)

        self.confidence = QLabel()
        self.confidence.setWordWrap(True)
        layout.addWidget(self.confidence)

        self.status = QLabel()
        self.status.setWordWrap(True)
        layout.addWidget(self.status)

        stop = QPushButton("Остановить калибровку")
        stop.clicked.connect(controller.stop_calibration)
        layout.addWidget(stop)

    def show_prompt(self, phrase, completed, confidence, status):
        self.phrase.setText(phrase)
        self.progress.setValue(completed)
        self.confidence.setText(f"Уверенность профиля: {confidence * 100:.0f}%")
        self.status.setText(status)

    def show_result(self, expected, recognized, score, completed, confidence):
        self.progress.setValue(completed)
        self.confidence.setText(f"Уверенность профиля: {confidence * 100:.0f}%")
        self.status.setText(
            f"Распознано: {recognized or 'ничего'}\n"
            f"Совпадение с фразой: {score * 100:.0f}%. "
            "Следующая фраза будет выбрана автоматически."
        )


class DyakTray:
    def __init__(self, app: QApplication):
        self.app = app
        self.config = load_config()
        self.daemon = None
        self.daemon_being_stopped = None
        self.restart_pending = False
        self.calibration_active = False
        self.calibration_ready = False
        self.calibration_dialog = None
        self.calibration_result_path = self.runtime_path("dyak-calibration-result.json")
        self.calibration_order = []
        self.calibration_position = 0
        self.calibration_results = []
        self.calibration_waiting_for_next = False
        icon = QIcon(str(ICON)) if ICON.is_file() else QIcon()
        self.tray = QSystemTrayIcon(
            icon if not icon.isNull()
            else QIcon.fromTheme("audio-input-microphone", QIcon.fromTheme("microphone-sensitivity-high"))
        )
        self.tray.setToolTip("Дьяк — русская диктовка")
        self.menu = QMenu()

        self.status_action = QAction("Статус: запуск…", self.menu)
        self.status_action.setEnabled(False)
        self.menu.addAction(self.status_action)
        self.menu.addSeparator()

        self.toggle_action = QAction("Начать / остановить диктовку", self.menu)
        self.toggle_action.triggered.connect(lambda: self.command("toggle"))
        self.menu.addAction(self.toggle_action)

        self.cancel_action = QAction("Отменить текущую запись", self.menu)
        self.cancel_action.triggered.connect(lambda: self.command("cancel"))
        self.menu.addAction(self.cancel_action)

        self.menu.addSeparator()
        settings_action = QAction("Открыть настройки", self.menu)
        settings_action.triggered.connect(self.show_settings)
        self.menu.addAction(settings_action)

        doctor_action = QAction("Проверить систему", self.menu)
        doctor_action.triggered.connect(lambda: self.command("doctor", notify=True))
        self.menu.addAction(doctor_action)

        quit_action = QAction("Выйти", self.menu)
        quit_action.triggered.connect(self.quit)
        self.menu.addAction(quit_action)

        self.tray.setContextMenu(self.menu)
        self.tray.activated.connect(self.on_activated)
        self.tray.show()

        self.settings = SettingsDialog(self)
        if not self.config["hide_window"]:
            self.settings.show()

        self.ensure_daemon()
        self.timer = QTimer()
        self.timer.timeout.connect(self.refresh_status)
        self.timer.start(1000)
        self.refresh_status()

    @staticmethod
    def runtime_path(name):
        runtime = Path(os.environ.get("XDG_RUNTIME_DIR", f"/tmp/dyak-{os.getuid()}"))
        runtime.mkdir(mode=0o700, parents=True, exist_ok=True)
        return runtime / name

    @staticmethod
    def calibration_profile_path():
        return Path.home() / ".local" / "share" / "dyak" / "calibration" / "profile.json"

    def start_calibration(self):
        if self.calibration_active:
            self.calibration_dialog.raise_()
            self.calibration_dialog.activateWindow()
            return
        try:
            status = subprocess.run(
                [str(BIN), "status"], text=True, capture_output=True, timeout=1
            )
            current = (status.stdout or status.stderr).strip()
        except Exception:
            current = "не запущен"
        if current not in {"idle", "не запущен"}:
            QMessageBox.warning(
                self.settings,
                "Калибровка недоступна",
                "Сначала завершите текущую запись или распознавание.",
            )
            return
        answer = QMessageBox.question(
            self.settings,
            "Калибровка голоса",
            "Новый профиль заменит предыдущий профиль калибровки. Начать?",
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.Yes,
        )
        if answer != QMessageBox.StandardButton.Yes:
            return

        self.calibration_active = True
        self.calibration_ready = False
        self.calibration_order = list(CALIBRATION_PHRASES)
        random.shuffle(self.calibration_order)
        self.calibration_position = 0
        self.calibration_results = []
        self.calibration_waiting_for_next = False
        try:
            self.calibration_result_path.unlink()
        except FileNotFoundError:
            pass
        self.calibration_dialog = CalibrationDialog(self)
        self.calibration_dialog.show_prompt(
            self.calibration_order[0],
            0,
            0.0,
            "Подготовка калибровки…",
        )
        self.calibration_dialog.show()
        self.calibration_dialog.raise_()
        self.calibration_dialog.activateWindow()
        self.restart_daemon()

    def stop_calibration(self):
        if not self.calibration_active:
            return
        self.calibration_active = False
        self.calibration_ready = False
        self.calibration_waiting_for_next = False
        try:
            self.calibration_result_path.unlink()
        except FileNotFoundError:
            pass
        if self.calibration_dialog:
            self.calibration_dialog.close()
            self.calibration_dialog = None
        self.restart_daemon()

    def calibration_confidence(self):
        if not self.calibration_results:
            return 0.0
        recent = self.calibration_results[-8:]
        return sum(item["score"] for item in recent) / len(recent)

    def poll_calibration(self, status):
        if not self.calibration_ready or not self.calibration_dialog:
            return
        if self.calibration_waiting_for_next:
            return
        if status == "recording":
            self.calibration_dialog.status.setText(
                "Идёт запись… произносите фразу естественно. "
                "Для завершения нажмите кнопку ещё раз."
            )
            return
        if status == "transcribing":
            self.calibration_dialog.status.setText("Распознаю запись…")
            return
        if not self.calibration_result_path.is_file():
            self.calibration_dialog.status.setText(
                f"Нажмите {self.config['hotkey']}, произнесите фразу и нажмите кнопку ещё раз."
            )
            return
        try:
            result = json.loads(self.calibration_result_path.read_text(encoding="utf-8"))
            self.calibration_result_path.unlink()
        except (OSError, ValueError):
            return
        if not result.get("ok"):
            self.calibration_dialog.status.setText(
                f"Запись не принята: {result.get('error', 'неизвестная ошибка')}. "
                "Повторите эту фразу."
            )
            return

        expected = self.calibration_order[self.calibration_position]
        recognized = str(result.get("text", ""))
        score = calibration_similarity(expected, recognized)
        self.calibration_results.append(
            {"expected": expected, "recognized": recognized, "score": score}
        )
        confidence = self.calibration_confidence()
        completed = len(self.calibration_results)
        self.calibration_dialog.show_result(
            expected, recognized, score, completed, confidence
        )

        enough = (
            completed >= CALIBRATION_MIN_SAMPLES
            and confidence >= 0.82
            and sum(item["score"] >= 0.70 for item in self.calibration_results[-8:]) >= 6
        )
        if enough or completed >= CALIBRATION_MAX_SAMPLES:
            self.finish_calibration()
            return
        self.calibration_position += 1
        self.calibration_waiting_for_next = True
        QTimer.singleShot(900, self.prepare_next_calibration_phrase)

    def prepare_next_calibration_phrase(self):
        if not self.calibration_active or not self.calibration_dialog:
            return
        self.calibration_waiting_for_next = False
        self.calibration_dialog.show_prompt(
            self.calibration_order[self.calibration_position],
            len(self.calibration_results),
            self.calibration_confidence(),
            f"Нажмите {self.config['hotkey']}, произнесите фразу и нажмите кнопку ещё раз.",
        )

    def build_calibration_profile(self):
        phrase_corrections = {}
        word_corrections = {}
        for item in self.calibration_results:
            expected = normalize_calibration_text(item["expected"])
            recognized = normalize_calibration_text(item["recognized"])
            score = item["score"]
            if not recognized or recognized == expected or score < 0.55:
                continue
            phrase = phrase_corrections.setdefault(
                recognized, {"to": expected, "count": 0}
            )
            phrase["to"] = expected
            phrase["count"] += 1

            matcher = difflib.SequenceMatcher(
                None, recognized.split(), expected.split()
            )
            for tag, old_start, old_end, new_start, new_end in matcher.get_opcodes():
                old = recognized.split()[old_start:old_end]
                new = expected.split()[new_start:new_end]
                if tag != "replace" or len(old) != len(new):
                    continue
                for source, target in zip(old, new):
                    if source == target:
                        continue
                    correction = word_corrections.setdefault(
                        source, {"to": target, "count": 0}
                    )
                    correction["to"] = target
                    correction["count"] += 1

        return {
            "version": 1,
            "method": "calibration-correction-v1",
            "samples": len(self.calibration_results),
            "confidence": round(self.calibration_confidence(), 4),
            "observations": self.calibration_results,
            "phrase_corrections": phrase_corrections,
            "word_corrections": word_corrections,
        }

    def finish_calibration(self):
        profile = self.build_calibration_profile()
        path = self.calibration_profile_path()
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        temporary = path.with_suffix(".json.tmp")
        temporary.write_text(
            json.dumps(profile, ensure_ascii=False, indent=2), encoding="utf-8"
        )
        temporary.replace(path)
        self.calibration_active = False
        self.calibration_ready = False
        self.calibration_waiting_for_next = False
        try:
            self.calibration_result_path.unlink()
        except FileNotFoundError:
            pass
        if self.calibration_dialog:
            self.calibration_dialog.show_prompt(
                "Калибровка завершена",
                len(self.calibration_results),
                profile["confidence"],
                "Профиль сохранён локально и будет применяться к следующим распознаваниям.",
            )
            QTimer.singleShot(1800, self.close_finished_calibration)
        self.restart_daemon()

    def close_finished_calibration(self):
        if self.calibration_active or not self.calibration_dialog:
            return
        self.calibration_dialog.close()
        self.calibration_dialog = None
        self.settings.status.setText("Калибровка голоса завершена; профиль сохранён")

    def ensure_daemon(self):
        if self.daemon_is_running():
            return
        LOG.parent.mkdir(parents=True, exist_ok=True)
        log = open(LOG, "ab", buffering=0)
        environment = os.environ.copy()
        if not self.config["hotkey_enabled"]:
            environment["GIGATYPE_NO_NATIVE_SHORTCUTS"] = "1"
        else:
            environment.pop("GIGATYPE_NO_NATIVE_SHORTCUTS", None)
        if not self.config["notifications"]:
            environment["GIGATYPE_NO_NOTIFY"] = "1"
        else:
            environment.pop("GIGATYPE_NO_NOTIFY", None)
        environment.pop("GIGATYPE_CALIBRATION_RESULT", None)
        if self.calibration_active:
            environment["GIGATYPE_CALIBRATION_RESULT"] = str(self.calibration_result_path)
            environment["GIGATYPE_NO_INSERT"] = "1"
            environment["GIGATYPE_NO_PERSONALIZATION"] = "1"
        else:
            environment.pop("GIGATYPE_NO_INSERT", None)
            environment.pop("GIGATYPE_NO_PERSONALIZATION", None)
        environment["GIGATYPE_HOTKEY"] = self.config["hotkey"]
        self.daemon = subprocess.Popen(
            [str(BIN), "daemon"],
            stdout=log,
            stderr=log,
            start_new_session=True,
            env=environment,
        )

    def daemon_is_running(self):
        try:
            return subprocess.run(
                [str(BIN), "status"], timeout=1, capture_output=True
            ).returncode == 0
        except (FileNotFoundError, subprocess.SubprocessError):
            return False

    def command(self, command, notify=False):
        try:
            result = subprocess.run([str(BIN), command], text=True, capture_output=True, timeout=120)
            text = (result.stdout or result.stderr).strip()
            if notify:
                self.show_notification("Дьяк", text or "Готово")
        except Exception as error:
            self.show_notification(
                "Дьяк", str(error), QSystemTrayIcon.MessageIcon.Warning
            )
        self.refresh_status()

    def show_notification(self, title, message, icon=QSystemTrayIcon.MessageIcon.Information):
        if self.config["notifications"]:
            self.tray.showMessage(title, message, icon)

    def refresh_status(self):
        try:
            result = subprocess.run([str(BIN), "status"], text=True, capture_output=True, timeout=1)
            status = (result.stdout or result.stderr).strip()
        except Exception:
            status = "не запущен"
        self.status_action.setText(f"Статус: {status or 'неизвестно'}")
        if self.calibration_active:
            self.poll_calibration(status)

    def on_activated(self, reason):
        if reason == QSystemTrayIcon.ActivationReason.DoubleClick:
            self.show_settings()
        elif reason == QSystemTrayIcon.ActivationReason.Trigger:
            self.command("toggle")

    def show_settings(self):
        self.settings.show()
        self.settings.raise_()
        self.settings.activateWindow()

    def persist(self):
        save_config(self.config)

    def set_hotkey_enabled(self, enabled):
        if enabled:
            self.config["hotkey_enabled"] = True
            self.persist()
            self.settings.awaiting_key = True
            self.settings.status.setText(
                "Нажмите нужную клавишу: F1–F24, обычную, "
                "клавишу цифрового блока или мультимедийную…"
            )
            self.settings.activateWindow()
            self.settings.setFocus()
            return
        error = set_kde_hotkey(None)
        if error:
            self.settings.hotkey.blockSignals(True)
            self.settings.hotkey.setChecked(True)
            self.settings.hotkey.blockSignals(False)
            self.settings.status.setText(error)
            return
        self.config["hotkey_enabled"] = False
        self.persist()
        self.settings.status.setText("Кнопка диктовки отключена")
        self.restart_daemon()

    def set_hotkey(self, hotkey):
        error = set_kde_hotkey(hotkey)
        if error:
            self.settings.awaiting_key = True
            self.settings.status.setText(error)
            return
        self.config["hotkey_enabled"] = True
        self.config["hotkey"] = hotkey
        self.persist()
        self.settings.status.setText(f"Кнопка диктовки: {hotkey}")
        self.restart_daemon()

    def restart_daemon(self):
        self.daemon_being_stopped = self.daemon
        try:
            subprocess.run([str(BIN), "quit"], timeout=2, capture_output=True)
        except Exception:
            pass
        self.daemon = None
        self.restart_pending = True
        self.wait_for_daemon_exit()

    def wait_for_daemon_exit(self):
        """Start the replacement only after the old daemon released its socket."""
        if not self.restart_pending:
            return
        if self.daemon_being_stopped is not None:
            if self.daemon_being_stopped.poll() is None:
                QTimer.singleShot(50, self.wait_for_daemon_exit)
                return
            self.daemon_being_stopped = None
        if self.daemon_is_running():
            QTimer.singleShot(50, self.wait_for_daemon_exit)
            return
        self.restart_pending = False
        self.ensure_daemon()
        if self.calibration_active and self.calibration_dialog:
            self.calibration_ready = True
            self.calibration_dialog.show_prompt(
                self.calibration_order[self.calibration_position],
                len(self.calibration_results),
                self.calibration_confidence(),
                f"Нажмите {self.config['hotkey']}, произнесите фразу и нажмите кнопку ещё раз.",
            )

    def set_autostart(self, enabled):
        command = "enable" if enabled else "disable"
        result = subprocess.run(
            ["systemctl", "--user", command, "dyak.service"],
            text=True,
            capture_output=True,
        )
        if result.returncode != 0:
            self.settings.autostart.blockSignals(True)
            self.settings.autostart.setChecked(not enabled)
            self.settings.autostart.blockSignals(False)
            self.show_notification(
                "Дьяк: автозапуск",
                (result.stderr or result.stdout).strip(),
                QSystemTrayIcon.MessageIcon.Warning,
            )
            return
        self.config["autostart"] = enabled
        self.persist()

    def set_hide_window(self, enabled):
        self.config["hide_window"] = enabled
        self.persist()

    def set_notifications(self, enabled):
        self.config["notifications"] = enabled
        self.persist()
        self.restart_daemon()

    def quit(self):
        try:
            subprocess.run([str(BIN), "quit"], timeout=2, capture_output=True)
        except Exception:
            pass
        if self.daemon and self.daemon.poll() is None:
            self.daemon.terminate()
        self.tray.hide()
        self.app.quit()


def main():
    open_settings = "--open-settings" in sys.argv[1:]
    instance_lock = acquire_single_instance_lock()
    if instance_lock is None:
        if open_settings:
            return open_settings_in_running_instance()
        return 0
    app = QApplication(sys.argv)
    app.setQuitOnLastWindowClosed(False)
    if not QSystemTrayIcon.isSystemTrayAvailable():
        print("Системный трей недоступен в текущей графической сессии", file=sys.stderr)
        return 1
    tray = DyakTray(app)
    signal.signal(
        signal.SIGUSR1,
        lambda _signum, _frame: QTimer.singleShot(0, tray.show_settings),
    )
    if open_settings:
        QTimer.singleShot(0, tray.show_settings)
    result = app.exec()
    instance_lock.close()
    return result


if __name__ == "__main__":
    raise SystemExit(main())
