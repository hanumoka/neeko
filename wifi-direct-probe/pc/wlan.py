"""Windows Wi-Fi 연결을 확인하고 바꾼다. wlanapi.dll을 직접 부르므로 Windows 표시 언어의 영향을 받지 않는다."""

import ctypes
import time
from ctypes import wintypes as w
from xml.sax.saxutils import escape

DIRECT_PROFILE = "zm-wifi-direct-probe"
CONNECTED = 1


class GUID(ctypes.Structure):
    _fields_ = [("a", w.DWORD), ("b", w.WORD), ("c", w.WORD), ("d", ctypes.c_ubyte * 8)]


class InterfaceInfo(ctypes.Structure):
    _fields_ = [("guid", GUID), ("description", ctypes.c_wchar * 256), ("state", w.DWORD)]


class InterfaceList(ctypes.Structure):
    _fields_ = [("count", w.DWORD), ("index", w.DWORD), ("items", InterfaceInfo * 1)]


class Ssid(ctypes.Structure):
    _fields_ = [("length", w.ULONG), ("bytes", ctypes.c_ubyte * 32)]


class Association(ctypes.Structure):
    _fields_ = [
        ("ssid", Ssid), ("bss_type", w.DWORD), ("bssid", ctypes.c_ubyte * 6), ("phy_type", w.DWORD),
        ("phy_index", w.ULONG), ("signal", w.ULONG), ("rx_kbps", w.ULONG), ("tx_kbps", w.ULONG),
    ]


class Connection(ctypes.Structure):
    _fields_ = [
        ("state", w.DWORD), ("mode", w.DWORD), ("profile", ctypes.c_wchar * 256), ("association", Association),
        ("security_enabled", w.BOOL), ("onex_enabled", w.BOOL), ("auth", w.DWORD), ("cipher", w.DWORD),
    ]


class AvailableNetwork(ctypes.Structure):
    _fields_ = [
        ("profile", ctypes.c_wchar * 256), ("ssid", Ssid), ("bss_type", w.DWORD), ("bssid_count", w.ULONG),
        ("connectable", w.BOOL), ("not_connectable_reason", w.DWORD), ("phy_count", w.ULONG),
        ("phy_types", w.DWORD * 8), ("more_phy_types", w.BOOL), ("signal", w.ULONG), ("secured", w.BOOL),
        ("auth", w.DWORD), ("cipher", w.DWORD), ("flags", w.DWORD), ("reserved", w.DWORD),
    ]


class NetworkList(ctypes.Structure):
    _fields_ = [("count", w.DWORD), ("index", w.DWORD), ("items", AvailableNetwork * 1)]


class ConnectionParameters(ctypes.Structure):
    _fields_ = [
        ("mode", w.DWORD), ("profile", w.LPCWSTR), ("ssid", ctypes.POINTER(Ssid)), ("bssids", ctypes.c_void_p),
        ("bss_type", w.DWORD), ("flags", w.DWORD),
    ]


class WlanError(Exception):
    pass


class Wlan:
    def __init__(self):
        self.api = ctypes.WinDLL("wlanapi")
        self.api.WlanFreeMemory.argtypes = [ctypes.c_void_p]
        self.handle = w.HANDLE()
        version = w.DWORD()
        self._check(self.api.WlanOpenHandle(2, None, ctypes.byref(version), ctypes.byref(self.handle)), "Wi-Fi 서비스를 열지")
        self.guid, self.description = self._first_interface()

    def _check(self, code, what):
        if code == 5:
            raise WlanError(f"{what} 못했습니다. Windows 설정의 「개인 정보 및 보안 > 위치」에서 위치와 데스크톱 앱 접근을 켜 주세요.")
        if code:
            raise WlanError(f"{what} 못했습니다. {ctypes.FormatError(code)} ({code})")

    def _items(self, pointer, item_type):
        offset = type(pointer.contents).items.offset
        array = (item_type * pointer.contents.count).from_address(ctypes.addressof(pointer.contents) + offset)
        return [item_type.from_buffer_copy(item) for item in array]

    def _first_interface(self):
        found = ctypes.POINTER(InterfaceList)()
        self._check(self.api.WlanEnumInterfaces(self.handle, None, ctypes.byref(found)), "Wi-Fi 어댑터를 찾지")
        try:
            items = self._items(found, InterfaceInfo)
        finally:
            self.api.WlanFreeMemory(found)
        if not items:
            raise WlanError("사용할 수 있는 Wi-Fi 어댑터가 없습니다.")
        item = next((i for i in items if i.state == CONNECTED), items[0])
        return item.guid, item.description

    def current(self):
        """지금 연결된 Wi-Fi를 돌려준다. 연결되어 있지 않으면 None이다."""
        size, data = w.DWORD(), ctypes.POINTER(Connection)()
        code = self.api.WlanQueryInterface(self.handle, ctypes.byref(self.guid), 7, None, ctypes.byref(size), ctypes.byref(data), None)
        if code == 5023:  # ERROR_INVALID_STATE: 연결 없음
            return None
        self._check(code, "현재 Wi-Fi를 확인하지")
        try:
            value = Connection.from_buffer_copy(data.contents)
        finally:
            self.api.WlanFreeMemory(data)
        return value if value.state == CONNECTED else None

    def visible(self, name):
        """주변에 이 이름의 Wi-Fi가 보이면 신호 세기(0~100)를, 보이지 않으면 None을 돌려준다."""
        found = ctypes.POINTER(NetworkList)()
        self._check(self.api.WlanGetAvailableNetworkList(self.handle, ctypes.byref(self.guid), 0, None, ctypes.byref(found)), "주변 Wi-Fi를 확인하지")
        try:
            items = self._items(found, AvailableNetwork)
        finally:
            self.api.WlanFreeMemory(found)
        signals = [i.signal for i in items if bytes(i.ssid.bytes[: i.ssid.length]) == name.encode()]
        return max(signals) if signals else None

    def scan(self, name):
        ssid = Ssid(len(name.encode()))
        ssid.bytes[: ssid.length] = name.encode()
        self.api.WlanScan(self.handle, ctypes.byref(self.guid), ctypes.byref(ssid), None, None)

    def wait_visible(self, name, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            self.scan(name)
            for _ in range(8):
                time.sleep(0.5)
                signal = self.visible(name)
                if signal is not None:
                    return signal
        return None

    def add_direct_profile(self, name, passphrase):
        xml = f"""<?xml version="1.0"?>
<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">
  <name>{DIRECT_PROFILE}</name>
  <SSIDConfig><SSID><name>{escape(name)}</name></SSID></SSIDConfig>
  <connectionType>ESS</connectionType>
  <connectionMode>manual</connectionMode>
  <MSM><security>
    <authEncryption><authentication>WPA2PSK</authentication><encryption>AES</encryption><useOneX>false</useOneX></authEncryption>
    <sharedKey><keyType>passPhrase</keyType><protected>false</protected><keyMaterial>{escape(passphrase)}</keyMaterial></sharedKey>
  </security></MSM>
</WLANProfile>"""
        reason = w.DWORD()
        # 2 = 현재 Windows 사용자에게만 저장한다. 관리자 권한이 필요 없다.
        self._check(self.api.WlanSetProfile(self.handle, ctypes.byref(self.guid), 2, xml, None, True, None, ctypes.byref(reason)), "임시 Wi-Fi 설정을 저장하지")

    def delete_direct_profile(self):
        self.api.WlanDeleteProfile(self.handle, ctypes.byref(self.guid), DIRECT_PROFILE, None)

    def connect(self, profile):
        parameters = ConnectionParameters(0, profile, None, None, 1, 0)
        self._check(self.api.WlanConnect(self.handle, ctypes.byref(self.guid), ctypes.byref(parameters), None), "Wi-Fi 연결을 요청하지")

    def wait_connected(self, profile, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            now = self.current()
            if now and now.profile == profile:
                return True
            time.sleep(0.05)
        return False

    def disconnect(self):
        self.api.WlanDisconnect(self.handle, ctypes.byref(self.guid), None)
