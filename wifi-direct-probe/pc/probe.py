"""폰과 직접 연결한 Wi-Fi로 PC 화면을 보낼 만한지 잰다.

사용법
  python probe.py                      PC가 폰 전용 Wi-Fi를 만들고, 폰이 접속하면 잰다. PC의 인터넷은 그대로 쓴다.
  python probe.py --phone-wifi         폰이 만든 Wi-Fi에 PC가 접속해 잰다. 재는 동안 PC의 Wi-Fi 인터넷이 끊긴다.
  python probe.py --host 192.168.0.10  지금 연결을 그대로 두고 그 주소의 폰을 잰다. 핫스팟이나 같은 공유기용이다.
  python probe.py --check              연결을 바꾸지 않고 이 PC에서 쓸 수 있는지만 확인한다.
"""

import argparse
import getpass
import json
import re
import socket
import struct
import sys
import time
from datetime import datetime
from pathlib import Path

import pcwifi
from wlan import DIRECT_PROFILE, Wlan, WlanError

NETWORK_NAME = "DIRECT-zm-probe"
PHONE_ADDRESS = "192.168.49.1"  # 안드로이드가 Wi-Fi Direct를 만들 때 쓰는 주소
PORT = 28650  # 안드로이드가 다른 앱에 임의로 배정하는 32768 이상을 피했다.
MAGIC = b"ZMP1"
PAYLOAD = 1200
FPS = 60
FRAME_SECONDS = 12
RATES = (25, 50, 80)  # Mbps. 폴드8 전체 해상도 60Hz에 필요한 속도는 약 47Mbps로 추정했다.

clock = time.perf_counter


class ProbeError(Exception):
    pass


def percentile(values, q):
    ordered = sorted(values)
    return round(ordered[int((len(ordered) - 1) * q)], 2) if ordered else None


def command(host, line, timeout=5.0, body=None):
    with socket.create_connection((host, PORT), timeout=timeout) as s:
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        s.sendall(line.encode() + b"\n")
        if body:
            body(s)
            s.shutdown(socket.SHUT_WR)
        reply = b""
        while not reply.endswith(b"\n"):
            chunk = s.recv(65536)
            if not chunk:
                raise ProbeError("폰이 답을 보내다 연결을 끊었습니다.")
            reply += chunk
    return json.loads(reply)


def wait_for_phone(host, seconds):
    """폰의 측정 서버가 답할 때까지 기다린다. 주소를 받는 시간도 여기에 들어간다."""
    deadline = clock() + seconds
    while True:
        try:
            info = command(host, "HELLO", timeout=1.0)
            if info.get("app") != "wifi-direct-probe":
                raise ProbeError("이 주소에서 다른 프로그램이 답했습니다.")
            return info
        except OSError as error:
            if clock() > deadline:
                raise ProbeError(f"폰의 측정 앱이 답하지 않습니다. 앱 화면이 켜져 있는지 확인하세요. ({error})") from error
            time.sleep(0.1)


class Link:
    """화면 데이터는 UDP로 보내고, 답장은 UDP나 TCP로 받는다."""

    def __init__(self, host, replies):
        self.udp, self.tcp, self.buffer = udp_socket(host), None, b""
        if replies == "tcp":
            self.tcp = socket.create_connection((host, PORT), timeout=5)
            self.tcp.sendall(b"REPLIES\n")
            while not self.buffer.endswith(b"\n"):
                self.buffer += self.tcp.recv(1) or b"\n"
            self.buffer = b""
            self.tcp.setblocking(False)
        self.send = self.udp.send

    def receive(self):
        if self.tcp is None:
            return receive(self.udp)
        try:
            self.buffer += self.tcp.recv(4096)
        except BlockingIOError:
            pass
        if not self.buffer or len(self.buffer) <= self.buffer[0]:
            return None
        size = self.buffer[0]
        message, self.buffer = self.buffer[1:size + 1], self.buffer[size + 1:]
        return message

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.udp.close()
        if self.tcp:
            self.tcp.close()


def choose_replies(host):
    """폰의 UDP 답장이 오지 않으면 TCP로 받는다. 폰에 VPN이 켜져 있으면 답장이 다른 연결로 나가기도 한다."""
    with Link(host, "udp") as link:
        for seq in range(20):
            link.send(MAGIC + b"\x01" + struct.pack(">I", seq))
            until = clock() + 0.05
            while clock() < until:
                if link.receive():
                    return "udp"
    return "tcp"


def udp_socket(host):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 4 * 1024 * 1024)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1024 * 1024)
    s.connect((host, PORT))
    s.setblocking(False)
    return s


def receive(s):
    try:
        return s.recv(2048)
    except (BlockingIOError, ConnectionResetError):
        return None


def measure_ping(host, replies, count=200):
    sent, received = {}, {}
    with Link(host, replies) as s:
        start = clock()
        for seq in range(count + 25):  # 마지막 25번은 보내지 않고 늦은 답만 기다린다.
            if seq < count:
                sent[seq] = clock()
                s.send(MAGIC + b"\x01" + struct.pack(">I", seq))
            while clock() < start + (seq + 1) * 0.02:
                data = s.receive()
                if data and data[:5] == MAGIC + b"\x02":
                    received.setdefault(struct.unpack(">I", data[5:9])[0], clock())
    times = [(received[k] - sent[k]) * 1000 for k in received if k in sent]
    return {
        "sent": count, "received": len(times),
        "msP50": percentile(times, 0.5), "msP95": percentile(times, 0.95), "msMax": percentile(times, 1.0),
    }


def measure_stream(host, seconds=6.0):
    block = bytes(256 * 1024)

    def body(s):
        s.settimeout(10)
        end = clock() + seconds
        while clock() < end:
            s.sendall(block)

    reply = command(host, "SINK", timeout=20, body=body)
    ms = reply["milliseconds"]
    return {"mbps": round(reply["bytes"] * 8 / ms / 1000, 1) if ms else None}


def measure_frames(host, mbps, run, replies):
    """초당 60장의 화면을 흉내 낸다. 한 장이 폰에 모두 모이면 폰이 답을 보낸다."""
    size = int(mbps * 1e6 / 8 / FPS)
    count = max(1, round(size / PAYLOAD))
    padding = bytes(PAYLOAD - 15)
    total = FPS * FRAME_SECONDS
    started, finished, late, send_failures = {}, {}, [], 0

    def drain():
        data = s.receive()
        if data and data[:5] == MAGIC + b"\x04":
            acked_run, frame = struct.unpack(">HI", data[5:11])
            if acked_run == run:
                finished.setdefault(frame, clock())

    with Link(host, replies) as s:
        begin = clock()
        for frame in range(total):
            due = begin + frame / FPS
            while clock() < due:
                drain()
            started[frame] = clock()
            late.append((started[frame] - due) * 1000)
            for index in range(count):
                # 한꺼번에 쏟지 않고 한 장을 5ms 안에 고르게 나눠 보낸다.
                if index % 8 == 0:
                    slot = started[frame] + 0.005 * index / count
                    while clock() < slot:
                        drain()
                try:
                    s.send(MAGIC + b"\x03" + struct.pack(">HIHH", run, frame, index, count) + padding)
                except BlockingIOError:
                    send_failures += 1
        end = clock()
        while clock() < end + 0.5:
            drain()
    report = command(host, f"REPORT {run}")
    times = [(finished[f] - started[f]) * 1000 for f in finished]
    return {
        "targetMbps": mbps, "framesSent": total, "framesCompleted": report["framesCompleted"],
        "packetsSent": total * count - send_failures, "packetsReceived": report["packets"], "sendFailures": send_failures,
        # 돌아온 답장이 적으면 아래 시간은 빨리 온 것만 센 값이다. PC가 늦게 보내기 시작한 시간은 아래 시간에 들어 있지 않다.
        "repliesReceived": len(finished), "startLateMsP99": percentile(late, 0.99), "startLateMsMax": percentile(late, 1.0),
        "sendSeconds": round(end - begin, 2),
        "msP50": percentile(times, 0.5), "msP95": percentile(times, 0.95), "msP99": percentile(times, 0.99), "msMax": percentile(times, 1.0),
        "phoneGapMsP99": report.get("gapMsP99"), "phoneGapMsMax": report.get("gapMsMax"),
    }


def verdict(row):
    complete = row["framesCompleted"] / row["framesSent"]
    if complete >= 0.995 and row["msP95"] is not None and row["msP95"] <= 16.7:
        return "충분"
    if complete >= 0.97 and row["msP95"] is not None and row["msP95"] <= 33.4:
        return "보완 필요"
    return "부족"


def pc_has_internet():
    try:
        socket.create_connection(("1.1.1.1", 443), timeout=2).close()
        return True
    except OSError:
        return False


def measure(host, info):
    result = {"phone": info, "pcInternetDuringTest": pc_has_internet()}
    replies = result["replies"] = choose_replies(host)
    print("1/3 왕복 시간을 재는 중입니다.")
    result["ping"] = measure_ping(host, replies)
    print("2/3 최고 속도를 재는 중입니다.")
    result["stream"] = measure_stream(host)
    result["frames"] = []
    base = int(time.time()) % 60000  # 앞서 잰 결과와 섞이지 않게 번호를 바꾼다.
    for i, rate in enumerate(RATES):
        print(f"3/3 초당 60장의 화면을 {rate}Mbps로 보내는 중입니다. ({FRAME_SECONDS}초)")
        result["frames"].append(measure_frames(host, rate, base + i, replies))
    return result


def report(result):
    phone, ping = result["phone"], result["ping"]
    lines = [f"측정 시각: {result['time']}", f"연결 방법: {result['mode']}", f"폰: {phone.get('model')}, 안드로이드 {phone.get('android')}"]
    if "connectSeconds" in result:
        lines.append(f"주파수: {phone.get('frequencyMHz')}MHz, PC가 보는 신호 {result['signal']}%, 연결 속도 {result['linkMbps']}Mbps")
        lines.append(f"처음 연결: {result['connectSeconds']}초")
        again = result.get("reconnectSeconds")
        lines.append(f"끊은 뒤 다시 연결: {again}초" if again is not None else "끊은 뒤 다시 연결: 실패")
    lines.append(f"측정 중 PC 인터넷: {'사용 가능' if result['pcInternetDuringTest'] else '끊김'}, 폰 인터넷: {phone.get('phoneInternet')}")
    if result.get("replies") == "tcp":
        lines.append("답장: 폰의 UDP 답장이 오지 않아 TCP로 받았다")
    if ping["received"]:
        lines.append(f"왕복 시간: 보통 {ping['msP50']}ms, 느린 5%는 {ping['msP95']}ms 이상, 최대 {ping['msMax']}ms, 응답 {ping['received']}/{ping['sent']}")
    else:
        lines.append("왕복 시간: 폰의 답장이 하나도 오지 않았습니다. PC의 방화벽이나 VPN이 막는지 확인하세요.")
    lines.append(f"최고 속도: {result['stream']['mbps']}Mbps")
    lines.append("")
    lines.append("화면 전송 (초당 60장. 시간은 PC가 보내기 시작해 폰이 다 받았다고 답할 때까지)")
    for row in result["frames"]:
        times = f"보통 {row['msP50']}ms, 느린 5%는 {row['msP95']}ms 이상, 느린 1%는 {row['msP99']}ms 이상, 최대 {row['msMax']}ms"
        lines.append(
            f"  {row['targetMbps']}Mbps: {verdict(row)} | 온전히 도착 {row['framesCompleted']}/{row['framesSent']}장"
            f" | {times if row['msP50'] is not None else '시간을 재지 못함'}"
        )
        if row["repliesReceived"] < row["framesCompleted"]:
            lines.append(f"    답장은 {row['repliesReceived']}장만 돌아왔다. 시간은 돌아온 답장만 센 값이다.")
        if row["startLateMsP99"] > 2 or row["sendFailures"]:
            lines.append(f"    PC가 제때 보내지 못했다. 느린 1%는 {row['startLateMsP99']}ms 넘게 늦게 보내기 시작했고, 보내지 못한 데이터는 {row['sendFailures']}개다.")
    lines.append("")
    lines.append("충분 = 99.5% 이상 온전히 도착하고 95%가 16.7ms 안에 도착. 보완 필요 = 97% 이상, 33.4ms 안. 유실 복구 없이 잰 값이며, 한 장을 5ms에 걸쳐 나눠 보내는 시간이 들어 있다.")
    return "\n".join(lines)


def save(result):
    folder = Path(__file__).parent / "results"
    folder.mkdir(exist_ok=True)
    path = folder / datetime.now().strftime("%Y%m%d-%H%M%S")
    path.with_suffix(".json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    path.with_suffix(".txt").write_text(report(result) + "\n", encoding="utf-8")
    return path.with_suffix(".txt")


def join_phone(wlan):
    """폰의 Wi-Fi에 접속하고, 측정 앱이 답할 때까지 걸린 시간을 잰다."""
    start = clock()
    wlan.connect(DIRECT_PROFILE)
    if not wlan.wait_connected(DIRECT_PROFILE, 20):
        raise ProbeError("폰의 Wi-Fi에 접속하지 못했습니다. 암호가 맞는지 확인하세요.")
    info = wait_for_phone(PHONE_ADDRESS, 20)
    return info, round(clock() - start, 2)


def restore(wlan, original):
    wlan.delete_direct_profile()
    if original is None:
        wlan.disconnect()
        return
    for _ in range(3):
        try:
            wlan.connect(original)
            if wlan.wait_connected(original, 15):
                print("원래 Wi-Fi로 돌아왔습니다.")
                return
        except WlanError as error:
            print(error)
        time.sleep(1)
    print("원래 Wi-Fi로 돌아가지 못했습니다. 작업 표시줄의 Wi-Fi 목록에서 직접 연결해 주세요.")


def run_direct():
    wlan = Wlan()
    passphrase = getpass.getpass("폰 앱에 표시된 암호를 입력하세요(화면에 보이지 않습니다): ").strip()
    if not re.fullmatch(r"[\x20-\x7e]{8,63}", passphrase):
        raise ProbeError("암호는 영문과 숫자 8자 이상이어야 합니다.")
    print(f"주변에서 {NETWORK_NAME}을 찾는 중입니다. 아직 인터넷은 그대로입니다.")
    if wlan.wait_visible(NETWORK_NAME, 20) is None:
        raise ProbeError("폰의 Wi-Fi가 보이지 않습니다. 앱에서 「Wi-Fi 만들기」를 눌렀는지 확인하세요. 원래 Wi-Fi는 그대로입니다.")
    before = wlan.current()
    original = before.profile if before else None
    print("폰을 찾았습니다. 지금부터 약 1분 동안 이 PC의 Wi-Fi 인터넷이 끊길 수 있습니다. 창을 닫지 마세요.")
    try:
        wlan.add_direct_profile(NETWORK_NAME, passphrase)
        info, seconds = join_phone(wlan)
        connection = wlan.current()
        if connection is None:
            raise ProbeError("접속한 직후 폰과 연결이 끊겼습니다.")
        link = connection.association
        result = {
            "time": datetime.now().isoformat(timespec="seconds"), "mode": "Wi-Fi Direct",
            "connectSeconds": seconds, "signal": link.signal, "linkMbps": link.tx_kbps // 1000,
        }
        result.update(measure(PHONE_ADDRESS, info))
        print("끊었다가 다시 연결해 봅니다.")
        wlan.disconnect()
        time.sleep(2)
        try:
            result["reconnectSeconds"] = join_phone(wlan)[1]
        except (ProbeError, WlanError) as error:
            result["reconnectSeconds"] = None
            result["reconnectError"] = str(error)
        return result
    finally:
        restore(wlan, original)


def run_pc_wifi():
    with pcwifi.PcWifi() as wifi:
        print(f"PC의 Wi-Fi를 켰습니다. 폰 앱에 이 암호를 넣고 「PC가 만든 Wi-Fi에 접속」을 누르세요: {pcwifi.password()}")
        host = wifi.wait_phone(180)
        start = clock()
        info = wait_for_phone(host, 20)
        print("폰이 접속했습니다. 약 1분 동안 폰 앱을 켜 두세요.")
        result = {"time": datetime.now().isoformat(timespec="seconds"), "mode": "PC가 만든 Wi-Fi", "phoneReadySeconds": round(clock() - start, 2)}
        result.update(measure(host, info))
        return result


def check():
    pcwifi.build()
    print("PC의 Wi-Fi 프로그램: 준비됨")
    wlan = Wlan()
    now = wlan.current()
    print(f"Wi-Fi 어댑터: {wlan.description}")
    print(f"현재 연결: {'있음' if now else '없음'}" + (f", 신호 {now.association.signal}%, 연결 속도 {now.association.tx_kbps // 1000}Mbps" if now else ""))
    wlan.add_direct_profile(NETWORK_NAME, "check-only-0000")
    wlan.delete_direct_profile()
    print("임시 Wi-Fi 설정을 저장하고 지울 수 있습니다.")
    signal = wlan.wait_visible(NETWORK_NAME, 5)
    print(f"폰의 Wi-Fi({NETWORK_NAME}): " + (f"보임, 신호 {signal}%" if signal is not None else "보이지 않음"))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--phone-wifi", action="store_true", help="폰이 만든 Wi-Fi에 접속해 잰다")
    parser.add_argument("--host", help="지금 연결에서 바로 잴 폰의 주소")
    parser.add_argument("--check", action="store_true", help="연결을 바꾸지 않고 준비 상태만 확인한다")
    args = parser.parse_args()
    try:
        if args.check:
            return check()
        if args.host:
            info = wait_for_phone(args.host, 5)
            result = {"time": datetime.now().isoformat(timespec="seconds"), "mode": "지금 연결 그대로"}
            result.update(measure(args.host, info))
        else:
            result = run_direct() if args.phone_wifi else run_pc_wifi()
    except (ProbeError, WlanError, pcwifi.PcWifiError, OSError) as error:
        sys.exit(f"\n측정하지 못했습니다. {error}")
    except KeyboardInterrupt:
        sys.exit("\n측정을 멈췄습니다.")
    path = save(result)
    print("\n" + report(result) + f"\n\n결과 파일: {path}")


if __name__ == "__main__":
    main()
