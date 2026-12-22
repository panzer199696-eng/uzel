"""Окно и трей приложения УЗЕЛ (ТЗ P7).

Окно — это pywebview вокруг страницы ``/ui`` ядра, трей — pystray. Своей
логики приватности здесь нет: кнопки бьют по HTTP в своё же ядро
(``/privacy/…``), чтобы состояние менялось в одном месте.

Тяжёлые импорты (webview, pystray, PIL, uvicorn) живут внутри функций:
``import uzel.desktop`` должен работать там, где GUI нет, и не тянуть
WinForms в тесты.

Подписи меню — функции, а не строки: язык можно сменить в окне, и меню
трея перерисуется уже на новом языке без перезапуска.
"""

from __future__ import annotations

import logging
import threading
from dataclasses import dataclass
from pathlib import Path

from .config import Settings
from .i18n import t

log = logging.getLogger(__name__)

# Как часто трей перечитывает /ui/api/status (ТЗ: «раз в несколько секунд»).
TRAY_REFRESH_S = 3.0
# Код возврата «ядро не поднялось»: в отличие от занятого порта, лечится повтором.
NOT_READY = 2
START_ATTEMPTS = 3
RETRY_PAUSE_S = 5.0
# Журнал приложения больше этого размера при старте уходит в app.log.1.
LOG_ROTATE_BYTES = 5 * 1024 * 1024


@dataclass
class AppOptions:
    host: str = "127.0.0.1"
    port: int = 8770
    window: bool = True  # False — только сервер и трей
    tray: bool = True
    hidden: bool = False  # окно создать скрытым: старт сразу в трей (автозагрузка)
    autoclose_s: float | None = None  # для проверок: закрыть окно через N секунд
    # Ядро само ведёт приём и ночную расшифровку. В тестах — False.
    services: bool = False


def tray_tooltip(status: dict) -> str:
    """Строка подсказки трея. Чистая функция от ответа ``/ui/api/status``."""
    privacy = status.get("privacy") or {}
    if privacy.get("код") == "allowed":
        pending = (status.get("queue") or {}).get("pending")
        tail = t("tray.tooltip.queue", n=pending) if isinstance(pending, int) else ""
        return t("tray.tooltip.recording", tail=tail)
    reason = privacy.get("причина") or t("tray.reason_unknown")
    return t("tray.tooltip.off", reason=reason)


def tray_title(status: dict) -> str:
    """Подсказка трея: запись + кулон. Windows режет подсказку на 127 символах."""
    from .tray_extras import device_line

    return f"{tray_tooltip(status)}\n{device_line(status)}"[:127]


_TRAY_COLORS = {
    "ok": (61, 168, 79, 255),  # пишем, кулон на связи
    "waiting": (222, 170, 40, 255),  # писать можно, но кулона нет в эфире
    "muted": (201, 61, 61, 255),  # пауза / приват / стоп-зона
}


def tray_image(state: bool | str):
    """Иконка трея 64×64: зелёный — пишем, жёлтый — кулона нет, красный — выключено.

    Рисуется в 256×256 со сглаживанием LANCZOS: скруглённый приборный корпус,
    белое трёхлепестковое кольцо узла вокруг центра и центральное ядро цвета
    состояния (пиксель (32, 32) сохраняет точный цвет ``_TRAY_COLORS``).
    """
    import math
    from PIL import Image, ImageDraw

    if isinstance(state, bool):
        state = "muted" if state else "ok"
    scale = 4
    hi = 64 * scale
    canvas = Image.new("RGBA", (hi, hi), (0, 0, 0, 0))
    draw = ImageDraw.Draw(canvas)
    fill = _TRAY_COLORS.get(state, _TRAY_COLORS["ok"])
    pad = 12
    draw.rounded_rectangle((pad, pad, hi - pad - 1, hi - pad - 1), radius=58, fill=fill)
    draw.rounded_rectangle(
        (pad + 4, pad + 4, hi - pad - 5, hi - pad - 5),
        radius=54,
        outline=(255, 255, 255, 55),
        width=4,
    )
    # Трёхлепестковый контур узла в кольце [56..92] px от центра — центр (128, 128) чистый.
    cx = cy = hi / 2.0
    pts = []
    steps = 120
    for i in range(steps + 1):
        a = 2.0 * math.pi * i / steps
        r = 72.0 + 13.0 * math.cos(3.0 * a)
        pts.append((cx + r * math.cos(a), cy + r * math.sin(a)))
    draw.line(pts, fill=(255, 255, 255, 230), width=13, joint="curve")
    image = canvas.resize((64, 64), Image.Resampling.LANCZOS)
    # Гарантируем точный цвет состояния в центральной точке (контракт тестов).
    image.putpixel((32, 32), fill)
    return image


def window_closer(window, stop: threading.Event) -> threading.Thread:
    """Поток, закрывающий окно по событию ``stop`` (пункт трея «Выход»)."""

    def ждать() -> None:
        stop.wait()
        try:
            window.destroy()
        except Exception:
            pass  # окно уже закрыто руками — выходим тихо

    return threading.Thread(target=ждать, name="uzel-closer", daemon=True)


def close_to_tray(window, stop: threading.Event):
    """Обработчик ``window.events.closing``: крестик прячет окно в трей.

    Раньше крестик закрывал окно, ``webview.start()`` возвращался и гасил
    трей вместе с ядром — запись молча прекращалась (06.10.2026). Теперь
    выйти можно только пунктом трея «Выход» (он ставит ``stop``).
    pywebview отменяет закрытие, если обработчик вернул False.
    """

    def on_closing() -> bool:
        if stop.is_set():
            return True  # «Выход» из трея — закрываем по-настоящему
        try:
            window.hide()
        except Exception:
            pass
        return False

    return on_closing


class CoreServer:
    """Ядро (uvicorn) в фоновом потоке — чтобы окну было что показывать."""

    def __init__(self, settings: Settings, options: AppOptions | None = None):
        self._settings = settings
        self._options = options or AppOptions()
        self._server = None
        self._thread: threading.Thread | None = None
        self._port = self._options.port

    @property
    def url(self) -> str:
        # Слушать «все интерфейсы» можно, подключиться к 0.0.0.0 на Windows —
        # нет: окно не дожидалось ядра и закрывалось. Ходим через петлю.
        host = self._options.host
        if host in ("0.0.0.0", "::", ""):
            host = "127.0.0.1"
        return f"http://{host}:{self._port}"

    def start(self) -> None:
        import socket

        import uvicorn

        from .app import create_app
        from .security import ensure_safe_listen_host

        host, port = self._options.host, self._options.port
        # Проверка по фактическому host, а не по settings.host: окно можно
        # попросить слушать и не петлевой адрес (P11, находка 1).
        ensure_safe_listen_host(host, self._settings.api_token)
        if port:
            # Занятый порт должен заканчиваться понятной строкой, а не
            # простынёй трейсбека изнутри uvicorn.
            probe = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            try:
                probe.bind((host, port))
            except OSError as exc:
                raise RuntimeError(t("tray.port_busy", port=port)) from exc
            finally:
                probe.close()

        self._server = uvicorn.Server(
            uvicorn.Config(
                create_app(self._settings, services=self._options.services),
                host=host,
                port=port,
                log_level=self._settings.log_level.lower(),
                # Журнал доступа выключен: телефон шлёт токен параметром
                # запроса, и каждая строка доступа клала его в app.log.
                access_log=False,
            )
        )
        self._thread = threading.Thread(
            target=self._server.run, name="uzel-core", daemon=True
        )
        self._thread.start()

    def _resolve_port(self) -> None:
        """Порт 0 («любой свободный») — узнаём фактический после подъёма."""
        if self._port != 0:
            return
        for server in getattr(self._server, "servers", None) or []:
            for sock in server.sockets:
                self._port = sock.getsockname()[1]
                return

    def wait_ready(self, timeout_s: float = 45.0) -> bool:
        """Опрашивает ``GET /health``, пока ядро не ответит. False — не дождались."""
        import time

        import httpx

        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            if self._server is not None and self._server.started:
                self._resolve_port()
                try:
                    response = httpx.get(f"{self.url}/health", timeout=2.0, trust_env=False)
                    if response.status_code == 200:
                        return True
                # Не OSError: httpx.ConnectError наследуется от HTTPError,
                # к OSError отношения не имеет — узкий except пропускал бы
                # обычный отказ соединения наружу и ронял запуск.
                except Exception:
                    pass
            time.sleep(0.1)
        return False

    def stop(self) -> None:
        if self._server is not None:
            self._server.should_exit = True
        if self._thread is not None:
            self._thread.join(timeout=10.0)


class TrayController:
    """Трей: иконка, меню и поток обновления по ``/ui/api/status``.

    Поток обязан завершаться при выходе — его гасит ``stop``-событие.
    """

    def __init__(
        self,
        server: CoreServer,
        stop: threading.Event,
        window=None,
        settings: Settings | None = None,
    ):
        from .tray_extras import (
            BatchNotice,
            BatteryAlerts,
            BridgeProcess,
            ReconnectNotice,
            load_tray_state,
        )

        self._server = server
        self._stop = stop
        self._window = window
        self._settings = settings
        self._icon = None
        self._thread: threading.Thread | None = None
        self._status: dict = {}
        self._last_menu_key: tuple | None = None
        data_dir = (
            settings.data_dir if settings is not None else Path.home() / "uzel-data"
        )
        self._logs = data_dir / "logs"
        self._state_path = data_dir / "tray.json"
        self._state = load_tray_state(self._state_path)
        self.bridge = BridgeProcess(
            server.url,
            self._logs / "bridge-pc.log",
            address=self._state.get("bridge_address"),
        )
        self._batch_notice = BatchNotice()
        self._battery = BatteryAlerts()
        self._reconnect = ReconnectNotice()

    def start(self) -> None:
        import pystray

        from .tray_extras import batch_line, batch_running, device_line

        Item = pystray.MenuItem
        def label(key: str):
            return lambda _i: t(key)

        self._icon = pystray.Icon(
            "УЗЕЛ",  # внутреннее имя значка, не подпись
            icon=tray_image("waiting"),
            title=t("tray.title"),
            menu=pystray.Menu(
                Item(lambda _i: device_line(self._status), None, enabled=False),
                Item(label("tray.open"), self._open_window, default=True),
                pystray.Menu.SEPARATOR,
                Item(
                    label("tray.bridge"),
                    self._toggle_bridge,
                    checked=lambda _i: self.bridge.alive,
                ),
                Item(
                    lambda _i: batch_line(self._status),
                    self._run_batch,
                    enabled=lambda _i: not batch_running(self._status),
                ),
                pystray.Menu.SEPARATOR,
                Item(label("tray.mute"), self._mute),
                Item(label("tray.pause"), self._pause),
                Item(label("tray.resume"), self._unmute),
                pystray.Menu.SEPARATOR,
                Item(label("tray.report"), self._open_report),
                Item(label("tray.bridge_log"), self._open_bridge_log),
                pystray.Menu.SEPARATOR,
                Item(label("tray.exit"), self._exit),
            ),
        )
        self._icon.run_detached()
        if self._state.get("bridge"):
            self.bridge.start()  # мост был включён до перезапуска — включаем снова
        self._thread = threading.Thread(
            target=self._refresh_loop, name="uzel-tray", daemon=True
        )
        self._thread.start()

    # мост, расшифровка, файлы

    def _toggle_bridge(self, *_args) -> None:
        from .tray_extras import save_tray_state

        if self.bridge.alive:
            self.bridge.stop()
            self._state["bridge"] = False
        else:
            self.bridge.start()
            self._state["bridge"] = True
        save_tray_state(self._state_path, self._state)
        self._refresh_menu(force=True)

    def _run_batch(self, *_args) -> None:
        """«Расшифровать сейчас» — тот же запрос, что шлёт кнопка в окне:
        прогон один на всё приложение, состояние держит ядро."""
        import httpx

        try:
            answer = httpx.post(
                f"{self._server.url}/ui/api/batch/start", timeout=10.0, trust_env=False
            ).json()
        except Exception:
            log.warning("не достучался до ядра: запуск расшифровки")
            self._notify(t("tray.notify.batch_no_core"))
            return
        if answer.get("started"):
            self._notify(t("tray.notify.batch_started"))
        else:
            reason = answer.get("reason") or "spawn_failed"
            self._notify(t(f"ui.batch.refused.{reason}"))
        if isinstance(answer.get("batch"), dict):
            self._status = {**self._status, "batch": answer["batch"]}
        self._refresh_menu(force=True)

    def _open_report(self, *_args) -> None:
        from datetime import date

        from .tray_extras import open_path

        report_dir = getattr(self._settings, "report_dir", None)
        if report_dir is None:
            self._notify(t("tray.notify.no_report_dir"))
            return
        path = Path(report_dir) / f"{date.today().isoformat()}.txt"
        if not open_path(path):
            self._notify(t("tray.notify.no_report"))

    def _open_bridge_log(self, *_args) -> None:
        from .tray_extras import open_path

        if not open_path(self._logs / "bridge-pc.log"):
            self._notify(t("tray.notify.no_bridge_log"))

    def _notify(self, text: str) -> None:
        if self._icon is None:
            return
        try:
            self._icon.notify(text, t("tray.title"))
        except Exception:
            log.info("уведомление не показано: %s", text)

    def _refresh_menu(self, *, force: bool = False) -> None:
        """Перерисовать меню, только если поменялось видимое: на Windows
        update_menu() пересобирает его целиком."""
        from .tray_extras import batch_line, device_line

        # Язык в ключе: смена языка в окне перерисовывает меню.
        key = (
            device_line(self._status),
            self.bridge.alive,
            batch_line(self._status),
            t("tray.open"),
        )
        if not force and key == self._last_menu_key:
            return
        self._last_menu_key = key
        try:
            self._icon.update_menu()
        except Exception:
            pass

    # пункты меню приватности бьют по HTTP в своё же ядро

    def _mute(self, *_args) -> None:
        self._post("/privacy/mute?minutes=30")

    def _pause(self, *_args) -> None:
        self._post("/privacy/pause")

    def _unmute(self, *_args) -> None:
        self._post("/privacy/unmute")

    def _post(self, path: str) -> None:
        import httpx

        try:
            httpx.post(f"{self._server.url}{path}", timeout=5.0, trust_env=False)
        except Exception:
            # Ядро недоступно — трей не падает. Именно Exception: ошибки
            # httpx не наследуются от OSError, и пункт меню уронил бы трей.
            log.warning("не достучался до ядра: %s", path)

    def _open_window(self, *_args) -> None:
        if self._window is None:
            return
        try:
            self._window.show()
        except Exception:
            pass  # окно уже закрыто — просто ничего не делаем

    def _exit(self, *_args) -> None:
        self._stop.set()

    def _refresh_loop(self) -> None:
        import httpx

        while not self._stop.wait(TRAY_REFRESH_S):
            try:
                response = httpx.get(
                    f"{self._server.url}/ui/api/status", timeout=3.0, trust_env=False
                )
                status = response.json()
            except Exception:
                continue  # ядро ещё не отвечает — попробуем в следующий такт
            self.apply(status)

    def apply(self, status: dict, *, now: float | None = None) -> None:
        """Красит иконку, подписывает трей, следит за мостом и зарядом."""
        import time

        from .tray_extras import device_info, tray_state

        self._status = status
        now = time.time() if now is None else now
        for message in (
            self._battery.observe(device_info(status).get("battery_percent")),
            self._reconnect.observe(status),
            self._watch_bridge(status, now),
            self._batch_notice.observe(status),
        ):
            if message:
                self._notify(message)
        if self._icon is None:
            return
        state = tray_state(status)
        try:
            if state != getattr(self, "_drawn_state", None):
                self._icon.icon = tray_image(state)
                self._drawn_state = state
            self._icon.title = tray_title(status)
        except Exception:
            pass  # погасший трей не должен ронять поток обновления
        self._refresh_menu()

    def _watch_bridge(self, status: dict, now: float) -> str | None:
        """Сторож: поднимает упавший мост и перезапускает зависший.

        Выключенный кулон — не повод: мост тогда жив и отчитывается
        «кулон отключён». Повод — мост молчит (12.10 завис на WinError).
        """
        from .tray_extras import BRIDGE_GRACE_S, bridge_hung

        if not self._state.get("bridge"):
            return None
        last = getattr(self, "_last_bridge_fix", 0.0)
        if now - last < BRIDGE_GRACE_S:
            return None  # не чаще раза в минуту — без карусели перезапусков
        if not self.bridge.alive:
            self._last_bridge_fix = now
            self.bridge.start()
            log.warning("мост с ПК упал — поднял заново")
            return None
        if bridge_hung(
            status, alive=True, started_at=self.bridge.started_at, now=now
        ):
            self._last_bridge_fix = now
            self.bridge.restart()
            log.warning("мост с ПК завис — перезапустил (%d-й раз)", self.bridge.restarts)
            return t("tray.notify.bridge_hung")
        return None

    def shutdown(self) -> None:
        self._stop.set()
        # Мост — дочерний процесс: при выходе гасим, иначе он держит кулон.
        # Галочку в tray.json не трогаем — при следующем запуске включится.
        self.bridge.stop()
        if self._thread is not None:
            self._thread.join(timeout=TRAY_REFRESH_S + 2.0)
        if self._icon is not None:
            try:
                self._icon.stop()
            except Exception:
                pass


def run_app(settings: Settings, options: AppOptions | None = None) -> int:
    """Поднимает ядро, трей и окно. Код возврата — для CLI и ярлыка."""
    options = options or AppOptions()
    server = CoreServer(settings, options)
    try:
        server.start()
    except RuntimeError as exc:
        print(exc)
        return 1

    if not server.wait_ready():
        print(t("tray.core_not_ready"))
        server.stop()
        return NOT_READY

    stop = threading.Event()

    window = None
    if options.window:
        import webview

        window = webview.create_window(
            t("tray.title"),
            f"{server.url}/ui",
            width=1180,
            height=800,
            hidden=options.hidden and options.tray,  # без трея скрытое окно не открыть
        )

    tray = None
    if options.tray:
        tray = TrayController(server, stop, window, settings)
        tray.start()

    # «Выход» в трее ставит событие, но webview.start() блокирует главный
    # поток до закрытия окна: без этого сторожа пункт меню молча ничего
    # не делал — а это конфигурация по умолчанию (окно + трей).
    if options.window and options.tray:
        window_closer(window, stop).start()
        if options.autoclose_s is None:  # проверкам с автозакрытием окно нужно закрыть
            window.events.closing += close_to_tray(window, stop)

    timer = None
    if options.autoclose_s is not None:
        if options.window:

            def close_window() -> None:
                try:
                    window.destroy()
                except Exception:
                    pass

            timer = threading.Timer(options.autoclose_s, close_window)
        else:
            timer = threading.Timer(options.autoclose_s, stop.set)
        timer.daemon = True
        timer.start()

    try:
        if options.window:
            import webview

            webview.start()  # блокируется до закрытия окна
        else:
            stop.wait()  # сервер с треем без окна — ждём «Выход» или таймер
    finally:
        stop.set()
        if timer is not None:
            timer.cancel()
        if tray is not None:
            tray.shutdown()
        server.stop()
    return 0


def _ensure_streams(log_path: Path) -> None:
    """Под ``pythonw`` (ярлык автозагрузки) ``sys.stdout``/``stderr`` — None:
    uvicorn на настройке журнала падает «Unable to configure formatter»,
    окно не поднимается вовсе и молча. Без консоли — пишем в файл."""
    import sys

    if sys.stdout is not None and sys.stderr is not None:
        return
    log_path.parent.mkdir(parents=True, exist_ok=True)
    try:
        # Один старый файл про запас: журнал не растёт без конца.
        if log_path.exists() and log_path.stat().st_size > LOG_ROTATE_BYTES:
            log_path.replace(log_path.with_name(log_path.name + ".1"))
    except OSError:
        pass  # журнал держит другой процесс — пишем в тот же файл дальше
    stream = open(log_path, "a", encoding="utf-8", buffering=1)  # noqa: SIM115
    if sys.stdout is None:
        sys.stdout = stream
    if sys.stderr is None:
        sys.stderr = stream


def main(argv: list[str] | None = None) -> int:
    """Точка входа ``ops/запуск-приложения.py`` (его зовёт ярлык автозагрузки)."""
    import argparse

    from .config import get_settings
    from .logging_setup import setup_logging

    from . import i18n

    settings = get_settings()
    i18n.configure(settings)
    parser = argparse.ArgumentParser(
        prog="uzel-app", description=t("cli.help.app_description")
    )
    parser.add_argument("--host", default=None, help=t("cli.help.host"))
    parser.add_argument("--port", type=int, default=None, help=t("cli.help.port"))
    parser.add_argument("--no-window", action="store_true", help=t("cli.help.no_window"))
    parser.add_argument("--no-tray", action="store_true", help=t("cli.help.no_tray"))
    parser.add_argument("--hidden", action="store_true", help=t("cli.help.hidden"))
    parser.add_argument(
        "--autoclose",
        type=float,
        default=None,
        help=t("cli.help.autoclose"),
    )
    args = parser.parse_args(argv)

    _ensure_streams(settings.data_dir / "logs" / "app.log")
    setup_logging(settings.log_level)
    options = AppOptions(
        host=args.host or settings.host,
        port=args.port if args.port is not None else settings.port,
        window=not args.no_window,
        tray=not args.no_tray,
        hidden=args.hidden,
        autoclose_s=args.autoclose,
        services=True,
    )
    try:
        code = run_with_retries(lambda: run_app(settings, options))
    except KeyboardInterrupt:
        return 0
    if code != 0 and args.hidden:
        # Автозапуск без окна и консоли: молчаливая смерть означала бы «запись
        # не идёт, и никто не знает» (так было 10.11.2026). Говорим вслух.
        _alert(t("tray.start_failed", log=settings.data_dir / "logs" / "app.log"))
    return code


def run_with_retries(start, *, attempts: int = START_ATTEMPTS, pause_s: float = RETRY_PAUSE_S) -> int:
    """Повторяет запуск, пока ядро «не поднялось»; другие исходы — сразу наружу."""
    import time

    code = NOT_READY
    for attempt in range(1, attempts + 1):
        code = start()
        if code != NOT_READY:
            return code
        log.warning("ядро не поднялось, попытка %d из %d", attempt, attempts)
        if attempt < attempts:
            time.sleep(pause_s)
    return code


def _alert(text: str) -> None:
    """Окно с сообщением об ошибке запуска (Windows). В тестах не вызывается."""
    import sys

    log.error(text)
    if sys.platform != "win32":
        return
    try:
        import ctypes

        ctypes.windll.user32.MessageBoxW(None, text, t("tray.title"), 0x10 | 0x40000)
    except Exception:
        pass


if __name__ == "__main__":
    raise SystemExit(main())
