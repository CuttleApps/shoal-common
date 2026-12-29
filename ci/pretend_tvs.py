"""A pretend Apple TV and a pretend Chromecast, for PretendTvTest.

The Apple TV's pairing and sealing are pyatv's own code, not ours, so a mistake shared by both ends
can't hide. The Chromecast reads messages with pychromecast's definitions for the same reason.
Prints each port, then one line of JSON for each thing it was told to do.
"""
import binascii
import datetime
import json
import plistlib
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from pyatv.auth.hap_session import HAPSession
from pyatv.auth.hap_srp import hkdf_expand
from pyatv.auth.hap_tlv8 import TlvValue, read_tlv
from pyatv.protocols.airplay.server_auth import BaseAirPlayServerAuth
from pyatv.support.chacha20 import Chacha20Cipher8byteNonce
from pyatv.support.http import HttpRequest
from pychromecast.generated import cast_channel_pb2 as pb

CODE = 2271
lock = threading.Lock()


def say(**what):
    with lock:
        print(json.dumps(what), flush=True)


def look(url):
    """Opens the video the way a TV would, and says what's in it."""
    run = subprocess.run(
        ["ffprobe", "-v", "error", "-allowed_extensions", "ALL", "-show_entries", "stream=codec_name:format=duration", "-of", "json", url],
        capture_output=True, text=True, timeout=60, env={"PATH": "/usr/local/bin:/usr/bin:/bin"},
    )
    if run.returncode:
        return {"error": run.stderr[-300:]}
    # Plays it to the end too, so every piece is fetched.
    play = subprocess.run(["ffmpeg", "-v", "error", "-allowed_extensions", "ALL", "-i", url, "-f", "null", "-"], capture_output=True, text=True, timeout=120, env={"PATH": "/usr/local/bin:/usr/bin:/bin"})
    found = json.loads(run.stdout)
    return {"codecs": sorted({s["codec_name"] for s in found["streams"]}), "seconds": round(float(found["format"]["duration"])), "error": play.stderr[-300:]}


# ---------------- Apple TV ----------------

class Pairing(BaseAirPlayServerAuth):
    """pyatv's side of pairing. It doesn't check who asks, so that's done here."""

    paired = {}

    def __init__(self):
        super().__init__("Pretend TV", pin=CODE)
        self.keys_ready = None

    def enable_encryption(self, output_key, input_key):
        self.keys_ready = (output_key, input_key)

    def _m1_verify(self, data):
        self.asked = data[TlvValue.PublicKey]
        return super()._m1_verify(data)

    def _m3_verify(self, data):
        key = hkdf_expand("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", self.shared_key)
        theirs = read_tlv(Chacha20Cipher8byteNonce(key, key).decrypt(data[TlvValue.EncryptedData], nonce=b"PV-Msg03"))
        who = theirs[TlvValue.Identifier]
        mine = self.keys.verify_pub.public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        Ed25519PublicKey.from_public_bytes(Pairing.paired[who]).verify(theirs[TlvValue.Signature], self.asked + who + mine)
        say(tv="apple", did="verified")
        return super()._m3_verify(data)

    def _m5_setup(self, data, transient):
        secret = binascii.unhexlify(self.session.key)
        key = hkdf_expand("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", secret)
        theirs = read_tlv(Chacha20Cipher8byteNonce(key, key).decrypt(data[TlvValue.EncryptedData], nonce=b"PS-Msg05"))
        who, public = theirs[TlvValue.Identifier], theirs[TlvValue.PublicKey]
        x = hkdf_expand("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", secret)
        Ed25519PublicKey.from_public_bytes(public).verify(theirs[TlvValue.Signature], x + who + public)
        Pairing.paired[who] = public
        say(tv="apple", did="paired")
        return super()._m5_setup(data, transient)


def reader(conn, seal):
    """Whole messages from a connection, opened if it's sealed."""
    buffer = b""
    while True:
        while b"\r\n\r\n" not in buffer:
            data = conn.recv(65536)
            if not data:
                return
            buffer += seal.decrypt(data)
        head, buffer = buffer.split(b"\r\n\r\n", 1)
        lines = head.decode().split("\r\n")
        headers = {k.lower(): v.strip() for k, v in (x.split(":", 1) for x in lines[1:])}
        size = int(headers.get("content-length", 0))
        while len(buffer) < size:
            buffer += seal.decrypt(conn.recv(65536))
        body, buffer = buffer[:size], buffer[size:]
        yield lines[0], headers, body


def apple(conn, peer):
    pairing, seal = Pairing(), HAPSession()
    state = dict(start=0.0, since=None, rate=0.0, url=None, info=None, starts=0)
    events = socket.create_server(("127.0.0.1", 0))

    def hold_events():
        secret = pairing.shared_key
        back, _ = events.accept()
        side = HAPSession()
        side.enable(hkdf_expand("Events-Salt", "Events-Write-Encryption-Key", secret), hkdf_expand("Events-Salt", "Events-Read-Encryption-Key", secret))
        back.sendall(side.encrypt(b"POST /command RTSP/1.0\r\nCSeq: 7\r\nContent-Length: 0\r\n\r\n"))
        for first, headers, _ in reader(back, side):
            say(tv="apple", did="event answered", first=first, cseq=headers.get("cseq"))

    def ask_time(port):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(5)
        s.sendto(struct.pack(">BBHIIIIIII", 0x80, 0xD2, 7, 0, 0, 0, 0, 0, 1234, 5678), ("127.0.0.1", port))
        answer = struct.unpack(">BBHIIIIIII", s.recv(128))
        say(tv="apple", did="time", kind=answer[1], echoed=answer[4:6] == (1234, 5678), right=abs(answer[6] - 2208988800 - time.time()) < 3)

    def position():
        return state["start"] + ((time.time() - state["since"]) * state["rate"] if state["since"] else 0)

    for first, headers, body in reader(conn, seal):
        method, path, protocol = first.split(" ")
        out, code = b"", 200
        if path in ("/pair-pin-start", "/pair-setup", "/pair-verify"):
            if path == "/pair-pin-start":
                say(tv="apple", did="shows code")
            else:
                request = HttpRequest(method, path, "HTTP", "1.1", {"X-Apple-HKP": headers["x-apple-hkp"], "CSeq": "1"}, body)
                try:
                    out = (pairing.handle_pair_setup if path == "/pair-setup" else pairing.handle_pair_verify)(request).body
                except KeyError:
                    code = 470
        elif not seal.chacha20:
            code = 470
        elif method == "SETUP":
            asked = plistlib.loads(body)
            threading.Thread(target=hold_events, daemon=True).start()
            threading.Thread(target=ask_time, args=(asked["timingPort"],), daemon=True).start()
            out = plistlib.dumps({"eventPort": events.getsockname()[1], "timingPort": 0}, fmt=plistlib.FMT_BINARY)
        elif path == "/play":
            asked = plistlib.loads(body)
            state["starts"] += 1
            if state["starts"] == 1:
                code = 500  # As real ones do now and then.
            else:
                state.update(url=asked["Content-Location"], start=asked["Start-Position-Seconds"], info=look(asked["Content-Location"]))
                say(tv="apple", did="play", start=state["start"], **state["info"])
        elif path.startswith("/rate"):
            state.update(start=position(), since=time.time(), rate=float(path.split("=")[1]))
            say(tv="apple", did="rate", rate=state["rate"])
        elif path.startswith("/scrub"):
            state.update(start=float(path.split("=")[1]), since=time.time())
            say(tv="apple", did="scrub", to=state["start"])
        elif path == "/stop":
            say(tv="apple", did="stop")
        elif path == "/playback-info" and state["info"]:
            at = min(position(), state["info"]["seconds"])
            over = at >= state["info"]["seconds"]
            out = plistlib.dumps({"duration": float(state["info"]["seconds"]), "position": at, "rate": 0.0 if over else state["rate"], "readyToPlay": True}, fmt=plistlib.FMT_XML)
        answer = f"{protocol} {code} OK\r\nCSeq: {headers.get('cseq', 1)}\r\nContent-Length: {len(out)}\r\n\r\n".encode() + out
        conn.sendall(seal.encrypt(answer))
        # The answer that ends pairing is still open; everything after it is sealed.
        if pairing.keys_ready and not seal.chacha20:
            seal.enable(*pairing.keys_ready)


# ---------------- Chromecast ----------------

NS = "urn:x-cast:com.google.cast."


def chromecast(conn, peer):
    state = dict(url=None, at=0.0, since=0.0, playing=False, seconds=0.0, volume=0.5, app=False, rate=1.0, connected=set())
    sending = threading.Lock()

    def send(source, namespace, what):
        m = pb.CastMessage(protocol_version=pb.CastMessage.CASTV2_1_0, source_id=source, destination_id="sender-0", namespace=NS + namespace, payload_type=pb.CastMessage.STRING, payload_utf8=json.dumps(what))
        data = m.SerializeToString()
        with sending:
            conn.sendall(struct.pack(">I", len(data)) + data)

    def where():
        return min(state["seconds"], state["at"] + ((time.time() - state["since"]) * state["rate"] if state["playing"] else 0))

    def media(request=0, over=False):
        status = {"mediaSessionId": 3, "playerState": "IDLE" if over else "PLAYING" if state["playing"] else "PAUSED", "currentTime": where(), "playbackRate": state["rate"], "media": {"duration": state["seconds"]}}
        if over:
            status["idleReason"] = "FINISHED"
        send("web-1", "media", {"type": "MEDIA_STATUS", "requestId": request, "status": [status]})

    def receiver(request):
        apps = [{"appId": "CC1AD845", "sessionId": "s1", "transportId": "web-1"}] if state["app"] else []
        send("receiver-0", "receiver", {"type": "RECEIVER_STATUS", "requestId": request, "status": {"applications": apps, "volume": {"level": state["volume"]}}})

    def watch():
        while state["url"]:
            time.sleep(0.1)
            if state["playing"] and where() >= state["seconds"]:
                state["playing"] = False
                media(over=True)
                return

    send("receiver-0", "tp.heartbeat", {"type": "PING"})
    stream = conn.makefile("rb")
    while head := stream.read(4):
        m = pb.CastMessage()
        m.ParseFromString(stream.read(struct.unpack(">I", head)[0]))
        what, kind = json.loads(m.payload_utf8), None
        kind, request = what["type"], what.get("requestId", 0)
        if m.namespace.endswith("connection"):
            if kind == "CONNECT":
                state["connected"].add(m.destination_id)
        elif m.destination_id not in state["connected"]:
            say(tv="chromecast", did="spoken to too early", kind=kind)
        elif kind in ("PING", "PONG"):
            say(tv="chromecast", did=kind.lower())
        elif kind == "LAUNCH":
            receiver(request)  # Not open yet.
            state["app"] = True
        elif m.namespace.endswith("cast.receiver"):
            if kind == "SET_VOLUME":
                state["volume"] = what["volume"]["level"]
                say(tv="chromecast", did="volume", level=round(state["volume"], 2))
            if kind == "STOP":
                say(tv="chromecast", did="stop")
            receiver(request)
        elif kind == "LOAD":
            info = look(what["media"]["contentId"])
            state.update(url=what["media"]["contentId"], at=what.get("currentTime", 0), since=time.time(), playing=True, seconds=float(info.get("seconds", 0)))
            say(tv="chromecast", did="play", start=state["at"], title=what["media"]["metadata"]["title"], pieces=what["media"].get("hlsVideoSegmentFormat"), type=what["media"]["contentType"], **info)
            if "seconds" not in info:
                send("web-1", "media", {"type": "LOAD_FAILED", "requestId": request})
                continue
            media(request)
            threading.Thread(target=watch, daemon=True).start()
        else:
            state.update(at=where(), since=time.time())
            if kind == "PAUSE":
                state["playing"] = False
            if kind == "PLAY":
                state["playing"] = True
            if kind == "SEEK":
                state["at"] = what["currentTime"]
            if kind == "SET_PLAYBACK_RATE":
                state["rate"] = what["playbackRate"]
            if kind != "GET_STATUS":
                say(tv="chromecast", did=kind.lower(), at=round(state["at"], 1))
            media(request)


def serve(name, handle, tls=None):
    door = socket.create_server(("127.0.0.1", 0))
    say(tv=name, port=door.getsockname()[1])

    def take(conn, peer):
        try:
            handle(tls.wrap_socket(conn, server_side=True) if tls else conn, peer)
        except (ConnectionError, ssl.SSLError):
            pass
        except Exception as e:  # The test shows what went wrong.
            say(tv=name, did="broke", why=repr(e))
            conn.close()

    def wait():
        while True:
            conn, peer = door.accept()
            threading.Thread(target=take, args=(conn, peer), daemon=True).start()

    threading.Thread(target=wait, daemon=True).start()


def certificate():
    key = rsa.generate_private_key(65537, 2048)
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "pretend")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key()).serial_number(1).not_valid_before(now - datetime.timedelta(1)).not_valid_after(now + datetime.timedelta(1)).sign(key, hashes.SHA256())
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    with tempfile.NamedTemporaryFile() as f:
        f.write(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()) + cert.public_bytes(serialization.Encoding.PEM))
        f.flush()
        context.load_cert_chain(f.name)
    return context


serve("apple", apple)
serve("chromecast", chromecast, certificate())
sys.stdin.read()  # Until the test lets go.
