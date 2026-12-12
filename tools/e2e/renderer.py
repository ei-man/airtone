"""Small DLNA test speaker. Run only on the emulator's private Docker bridge."""

import array
import socket
import sys
import threading
import time
import uuid
import wave
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.request import urlopen
from xml.etree import ElementTree

name = sys.argv[1]
address = socket.gethostbyname(socket.gethostname())
udn = f"uuid:{uuid.uuid4()}"
device = "urn:schemas-upnp-org:device:MediaRenderer:1"
services = "".join(
    f"<service><serviceType>urn:schemas-upnp-org:service:{kind}:1</serviceType>"
    f"<controlURL>/{kind}</controlURL></service>" for kind in ("AVTransport", "RenderingControl")
)
description = (f'<root xmlns="urn:schemas-upnp-org:device-1-0"><device><deviceType>{device}</deviceType>'
               f"<friendlyName>{name}</friendlyName><UDN>{udn}</UDN>"
               f"<serviceList>{services}</serviceList></device></root>")


def discover():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.bind(("", 1900))
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP,
                        socket.inet_aton("239.255.255.250") + socket.inet_aton(address))
        while True:
            data, source = sock.recvfrom(4096)
            if data.startswith(b"M-SEARCH"):
                reply = (f"HTTP/1.1 200 OK\r\nST: {device}\r\nUSN: {udn}::{device}\r\n"
                         f"LOCATION: http://{address}:8000/device.xml\r\n\r\n")
                sock.sendto(reply.encode(), source)


class Player:
    url = ""
    volume = 0
    worker = None

    def play(self):
        try:
            self.stream()
        except ConnectionResetError:
            pass

    def stream(self):
        with urlopen(self.url, timeout=5) as response, wave.open(response) as stream:
            assert (stream.getframerate(), stream.getnchannels(), stream.getsampwidth()) == (44100, 2, 2)
            # Play the WAV in real time, including the sender's lead-in silence.
            start = time.monotonic()
            while self.worker is threading.current_thread():
                block = array.array("h", stream.readframes(441))
                if not block:
                    return
                gain = self.volume / 100
                time.sleep(max(0, start + stream.tell() / 44100 - time.monotonic()))
                sys.stdout.buffer.write(array.array("h", (int(x * gain) for x in block)))


player = Player()


class Control(BaseHTTPRequestHandler):
    def log_request(self, *args):
        pass

    def reply(self, body):
        data = body.encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/xml")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.reply(description)

    def do_POST(self):
        service, action = self.headers["SOAPACTION"].strip('"').split("#")
        args = ElementTree.fromstring(self.rfile.read(int(self.headers["Content-Length"])))
        result = ""
        if action == "SetAVTransportURI":
            player.url = args.findtext(".//CurrentURI")
            if not player.url.startswith(f"http://{self.client_address[0]}:"):
                return self.send_error(400)
        elif action == "SetVolume":
            player.volume = int(args.findtext(".//DesiredVolume"))
        elif action == "Play":
            player.worker = threading.Thread(target=player.play, daemon=True)
            player.worker.start()
        elif action == "Stop":
            player.worker = None
        elif action == "GetTransportInfo":
            state = "PLAYING" if player.worker and player.worker.is_alive() else "STOPPED"
            result = f"<CurrentTransportState>{state}</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus>"
        elif action == "GetMediaInfo":
            result = f"<CurrentURI>{player.url}</CurrentURI>"
        else:
            return self.send_error(400)
        self.reply(f'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>'
                   f'<u:{action}Response xmlns:u="{service}">{result}</u:{action}Response></s:Body></s:Envelope>')


server = HTTPServer(("", 8000), Control)
threading.Thread(target=discover, daemon=True).start()
server.serve_forever()
