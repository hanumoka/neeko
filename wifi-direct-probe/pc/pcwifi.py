"""PC가 폰 전용 Wi-Fi를 만들게 한다. Windows에 들어 있는 컴파일러만 쓰므로 따로 설치할 것이 없다."""

import os
import queue
import secrets
import subprocess
import threading
from pathlib import Path

NETWORK_NAME = "DIRECT-zm-neeko"
SOURCE = Path(__file__).with_name("PcWifi.cs")
PROGRAM = Path(__file__).parent / "build" / "PcWifi.exe"


class PcWifiError(Exception):
    pass


def build():
    if PROGRAM.exists() and PROGRAM.stat().st_mtime >= SOURCE.stat().st_mtime:
        return
    windows = Path(os.environ["WINDIR"])
    framework, metadata = windows / "Microsoft.NET/Framework64/v4.0.30319", windows / "System32/WinMetadata"
    references = [framework / f"{n}.dll" for n in (
        "System.Runtime", "System.Runtime.WindowsRuntime", "System.Runtime.InteropServices.WindowsRuntime", "System.Threading.Tasks", "System.Windows.Forms")]
    references += [metadata / f"Windows.{n}.winmd" for n in ("Devices", "Foundation", "Networking", "Security")]
    PROGRAM.parent.mkdir(exist_ok=True)
    done = subprocess.run(
        [str(framework / "csc.exe"), "/nologo", "/utf8output", "/platform:x64", f"/out:{PROGRAM}", *(f"/r:{r}" for r in references), str(SOURCE)],
        capture_output=True, encoding="utf-8", errors="replace")
    if done.returncode:
        raise PcWifiError(f"PC의 Wi-Fi 프로그램을 만들지 못했습니다.\n{done.stdout.strip()}")


def password():
    """이 PC에서 한 번 만든 암호를 계속 쓴다. 저장소 밖에 둔다."""
    path = Path(os.environ["LOCALAPPDATA"]) / "neeko" / "wifi-password.txt"
    if not path.exists():
        path.parent.mkdir(exist_ok=True)
        path.write_text("".join(secrets.choice("abcdefghjkmnpqrstuvwxyz23456789") for _ in range(12)), encoding="ascii")
    return path.read_text(encoding="ascii").strip()


class PcWifi:
    def __enter__(self):
        build()
        self.lines = queue.Queue()
        self.process = subprocess.Popen(
            [str(PROGRAM)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8", errors="replace")
        threading.Thread(target=self._read, daemon=True).start()
        self.process.stdin.write(f"{NETWORK_NAME}\n{password()}\n")
        self.process.stdin.flush()
        try:
            self._wait("STARTED", 15)
        except BaseException:
            self.__exit__()
            raise
        return self

    def __exit__(self, *_):
        self.process.stdin.close()
        try:
            self.process.wait(10)
        except subprocess.TimeoutExpired:
            self.process.kill()

    def _read(self):
        for line in self.process.stdout:
            self.lines.put(line.strip())
        self.lines.put("ERROR 프로그램이 끝났습니다")

    def _wait(self, word, seconds):
        while True:
            try:
                kind, _, value = self.lines.get(timeout=seconds).partition(" ")
            except queue.Empty:
                raise PcWifiError("PC의 Wi-Fi를 켜지 못했습니다. Wi-Fi가 켜져 있는지, 모바일 핫스팟이 꺼져 있는지 확인하세요."
                                  if word == "STARTED" else "폰이 접속하지 않았습니다. 폰 앱에 넣은 암호를 확인하세요.") from None
            if kind == word:
                return value
            if kind == "ERROR":
                raise PcWifiError(f"PC의 Wi-Fi에 문제가 생겼습니다. {value}")

    def wait_phone(self, seconds):
        return self._wait("PHONE", seconds)
