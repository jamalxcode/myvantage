"""Fake Vantage InFusion controller for testing MyVantage without real hardware.

ACI XML on 2001 and host commands on 3001. Login: admin / pw. Simulates areas, loads,
a load group, a blind, a task and a CC-STAT thermostat (with its child Temperature
objects), and pushes S:LOAD / S:BLIND / S:THERMOP / S:THERMFAN / S:TEMP on changes.

Usage:  python3 tools/fake_vantage.py [logfile] [--tls] [--no-echo]
  --tls      also serve TLS on 2010/3010; needs cert.pem + key.pem next to this file:
             openssl req -x509 -newkey rsa:2048 -nodes -keyout key.pem -out cert.pem -days 30 -subj /CN=InFusion
  --classic-thermo  refuse INVOKE Thermostat.*; only the classic GETTHERMTEMP/THERMOP/... work
  --no-echo  don't answer ECHO, like firmware that lacks it (tests the VERSION keepalive)
  --silent=2010,2001  these ports accept connections but never answer, like a router that
             silently drops them (the app sees a timeout, not "connection refused")
  --drop-after=S  close every host-command connection S seconds after login (a flapping link)
  --latency=MS    delay every host-command reply by MS milliseconds (a slow mobile link)
  --junk          mix odd lines into the host-command stream: blank lines, unknown status
                  messages, stray replies, garbage bytes (tests that nothing crashes)
  --max-conns=N   accept at most N host-command connections at once; more are closed at
                  once, like a controller's session limit (also shows leaked connections)
  --idle-timeout=S  close a host-command connection that sent nothing for S seconds, the way a
                  controller eventually frees a connection whose phone vanished
From the Android emulator the host machine is 10.0.2.2."""
import re, socketserver, threading, time, sys

USER, PASS = "admin", "pw"
AREAS = {1: "Kitchen", 2: "Living Room"}
LOADS = {10: ("Pendants", 1, "Incandescent", 0.0), 11: ("Island", 1, "LED", 40.0),
         12: ("Fan", 2, "High Voltage Relay", 0.0), 13: ("Lamps", 2, "LED", 100.0)}
levels = {vid: l[3] for vid, l in LOADS.items()}
# CC-STAT thermostat 50 with child Temperature objects (Parent Position 1 indoor, 3 cool, 4 heat)
thermo = {"indoor": 23.0, "cool": 25.0, "heat": 5.0, "mode": "Auto", "fan": "Off", "status": "Off"}
TEMP_CHILD = {"indoor": (51, 1), "cool": (52, 3), "heat": (53, 4)}
clients, lock = [], threading.Lock()
log = open(next((a for a in sys.argv[1:] if not a.startswith("--")), "/dev/stdout"), "a", buffering=1)

def objects(types):
    out = []
    if "Area" in types:
        out += [f'<Object VID="{v}"><Area VID="{v}"><Name>{n}</Name></Area></Object>' for v, n in AREAS.items()]
    if "Load" in types:
        out += [f'<Object VID="{v}"><Load VID="{v}"><Name>{n}</Name><Area>{a}</Area><LoadType>{t}</LoadType></Load></Object>'
                for v, (n, a, t, _) in LOADS.items()]
    if "LoadGroup" in types:
        out.append('<Object VID="20"><LoadGroup VID="20"><Name>All Kitchen</Name><Area>1</Area></LoadGroup></Object>')
    if "QISBlind" in types:
        out.append('<Object VID="30"><QISBlind VID="30"><Name>Patio Shade</Name><Area>2</Area></QISBlind></Object>')
    if "Thermostat" in types:
        out.append('<Object VID="50"><Thermostat VID="50"><Name>Hallway Thermostat</Name><Area>2</Area></Thermostat></Object>')
    if "Temperature" in types:
        out += [f'<Object VID="{v}"><Temperature VID="{v}"><Name>{k}</Name><Parent Position="{pos}">50</Parent></Temperature></Object>'
                for k, (v, pos) in TEMP_CHILD.items()]
    if "Task" in types:
        out.append('<Object VID="40"><Task VID="40"><Name>Movie Time</Name><Area>2</Area></Task></Object>')
    return out

class ACI(socketserver.StreamRequestHandler):
    def handle(self):
        filters, buf = {}, b""
        while True:
            chunk = self.request.recv(65536)
            if not chunk: return
            buf += chunk
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                s = line.decode()
                log.write(f"ACI < {s[:120]}\n")
                if s.startswith("<ILogin>"):
                    ok = f"<User>{USER}</User>" in s and f"<Password>{PASS}</Password>" in s
                    self.wfile.write(f"<ILogin><Login><return>{str(ok).lower()}</return></Login></ILogin>\n".encode())
                elif "<GetSysInfo>" in s:   # a single controller: no peers
                    self.wfile.write(b"<IIntrospection><GetSysInfo><return><SysInfo><Peers></Peers></SysInfo></return></GetSysInfo></IIntrospection>\n")
                elif "<OpenFilter>" in s:
                    h = len(filters) + 1
                    filters[h] = objects(re.findall(r"<ObjectType>(.*?)</ObjectType>", s))
                    self.wfile.write(f"<IConfiguration><OpenFilter><return>{h}</return></OpenFilter></IConfiguration>\n".encode())
                elif "<GetFilterResults>" in s:
                    h = int(re.search(r"<hFilter>(\d+)</hFilter>", s).group(1))
                    page, filters[h] = filters[h][:2], filters[h][2:]   # small pages to exercise paging
                    self.wfile.write(("<IConfiguration><GetFilterResults><return>" + "".join(page) +
                                      "</return></GetFilterResults></IConfiguration>\n").encode())
                elif "<CloseFilter>" in s:
                    self.wfile.write(b"<IConfiguration><CloseFilter><return>true</return></CloseFilter></IConfiguration>\n")

def broadcast(msg):
    with lock:
        for c in list(clients):
            try: c.write(msg.encode())
            except Exception: pass

def opt(name, default=None):
    return next((a.split("=", 1)[1] for a in sys.argv if a.startswith(f"--{name}=")), default)
DROP_AFTER = float(opt("drop-after", 0)); LATENCY = float(opt("latency", 0)) / 1000
MAX_CONNS = int(opt("max-conns", 0)); JUNK = "--junk" in sys.argv
IDLE = float(opt("idle-timeout", 0))
JUNK_LINES = ["", "   ", "S:WHATEVER 1 2 3", "R:NOTHING_ASKED", "S:LOAD", "S:LOAD abc", "S:TEMP 51 hot",
              "S:THERMOP 50", "EL: 1 2 3", "\x00\x01garbage\xff", "S:BLIND 30"]

class Host(socketserver.StreamRequestHandler):
    def handle(self):
        authed, status = False, set()
        with lock:
            if MAX_CONNS and len(clients) >= MAX_CONNS:
                log.write(f"REFUSED: {len(clients)} connections open\n"); return
            clients.append(self.wfile)
            log.write(f"CONN open ({len(clients)} now)\n")
        if DROP_AFTER:
            sock = self.request
            threading.Timer(DROP_AFTER, lambda: (log.write("DROP connection\n"), sock.shutdown(2))).start()
        import random
        last = [time.time()]
        if IDLE:
            def reap(sock=self.request):
                while True:
                    time.sleep(1)
                    if time.time() - last[0] > IDLE:
                        log.write("IDLE connection closed\n")
                        try: sock.shutdown(2)
                        except OSError: pass
                        return
            threading.Thread(target=reap, daemon=True).start()
        try:
            for raw in self.rfile:
                last[0] = time.time()
                s = raw.decode(errors="replace").strip()
                log.write(f"CMD < {s}\n")
                t = s.split(" ")
                v = t[0].upper()
                def r(x):
                    if LATENCY: time.sleep(LATENCY)
                    if JUNK and random.random() < 0.3:
                        self.wfile.write((random.choice(JUNK_LINES) + "\r\n").encode("latin-1", "replace"))
                    self.wfile.write((x + "\r\n").encode())
                if v == "LOGIN":
                    ok = len(t) >= 3 and t[1].strip('"') == USER and t[2].strip('"') == PASS
                    authed = ok
                    r("R:LOGIN SUCCESSFUL" if ok else "R:ERROR:23 Login Failed")
                elif not authed: r(f"R:ERROR:21 Login Required")
                elif v == "STATUS": status.add(t[1]); r(f"R:STATUS {t[1]}")
                elif v == "ECHO":
                    if "--no-echo" not in sys.argv: r("R:ECHO")   # some firmware may not answer
                elif v == "GETLOAD":
                    vid = int(t[1])
                    r(f"R:GETLOAD {vid} {levels[vid]:.3f}" if vid in levels else f"R:ERROR:7 Invalid Object")
                elif v == "LOAD":
                    vid, lv = int(t[1]), float(t[2])
                    if vid not in levels: r(f"R:ERROR:7 Invalid Object"); continue
                    levels[vid] = lv; r(f"R:LOAD {vid} {lv:.3f}")
                    broadcast(f"S:LOAD {vid} {lv:.3f}\r\n")
                elif v == "GETBLIND": r(f"R:GETBLIND {t[1]} 30.000")
                elif v == "BLIND": r(f"R:BLIND {t[1]} {t[2]}")
                elif v == "INVOKE":
                    vid = int(t[1])
                    if t[2] == "Task.Start" and vid == 40:
                        r(f"R:INVOKE {vid} 0 Task.Start")
                        for lv in (10, 11):
                            levels[lv] = 20.0; broadcast(f"S:LOAD {lv} 20.000\r\n")
                    elif t[2] == "Blind.GetPosition" and vid == 30:
                        r(f"R:INVOKE {vid} 30.000 Blind.GetPosition")
                    elif t[2] in ("Blind.Open", "Blind.Close", "Blind.Stop") and vid == 30:
                        r(f"R:INVOKE {vid} 0 {t[2]}")
                        broadcast(f"S:BLIND {vid} {100.0 if t[2] == 'Blind.Open' else 0.0:.3f}\r\n")
                    elif t[2] == "Load.SetLevel" and vid == 20:
                        r(f"R:LOAD {vid} {float(t[3]):.3f}")   # legacy reply, as older firmware sends
                        for lv in (10, 11):
                            levels[lv] = float(t[3]); broadcast(f"S:LOAD {lv} {float(t[3]):.3f}\r\n")
                    elif vid == 50 and t[2].startswith("Thermostat.") and "--classic-thermo" in sys.argv:
                        r("R:ERROR:6 Syntax Error")   # firmware without the Thermostat INVOKE interface
                    elif vid == 50 and t[2].startswith("Thermostat."):
                        m = t[2].split(".", 1)[1]
                        gets = {"GetIndoorTemperature": "indoor", "GetHeatSetPoint": "heat", "GetCoolSetPoint": "cool",
                                "GetOperationMode": "mode", "GetFanMode": "fan", "GetStatus": "status"}
                        if m in gets:
                            val = thermo[gets[m]]
                            r(f"R:INVOKE 50 {val:.3f} {t[2]}" if isinstance(val, float) else f"R:INVOKE 50 {val} {t[2]}")
                        elif m in ("SetHeatSetPoint", "SetCoolSetPoint"):
                            key = "heat" if "Heat" in m else "cool"
                            thermo[key] = float(t[3]); r(f"R:INVOKE 50 0 {t[2]} {t[3]}")
                            broadcast(f"S:TEMP {TEMP_CHILD[key][0]} {thermo[key]:.3f}\r\n")
                        elif m == "SetOperationMode":
                            thermo["mode"] = ["Off", "Cool", "Heat", "Auto"][int(t[3])]; r(f"R:INVOKE 50 0 {t[2]} {t[3]}")
                            thermo["status"] = {"Cool": "Cooling", "Heat": "Heating"}.get(thermo["mode"], "Off")
                            broadcast(f"S:THERMOP 50 {thermo['mode'].upper()}\r\n")
                        elif m == "SetFanMode":
                            thermo["fan"] = ["Off", "On"][int(t[3])]; r(f"R:INVOKE 50 0 {t[2]} {t[3]}")
                            broadcast(f"S:THERMFAN 50 {'ON' if t[3] == '1' else 'AUTO'}\r\n")
                        else: r("R:ERROR:4 Invalid parameter")
                    else: r(f"R:ERROR:7 Invalid Object")
                elif v in ("GETTHERMTEMP", "GETTHERMOP", "GETTHERMFAN", "THERMTEMP", "THERMOP", "THERMFAN") and t[1] == "50":
                    # Classic thermostat commands (aiovantage's old host-command notes).
                    if v == "GETTHERMTEMP": r(f"R:GETTHERMTEMP 50 {t[2].upper()} {thermo[t[2].lower()]:.3f}")
                    elif v == "GETTHERMOP": r(f"R:GETTHERMOP 50 {thermo['mode'].upper()}")
                    elif v == "GETTHERMFAN": r(f"R:GETTHERMFAN 50 {'ON' if thermo['fan'] == 'On' else 'AUTO'}")
                    elif v == "THERMTEMP":
                        key = t[2].lower(); thermo[key] = float(t[3]); r(f"R:THERMTEMP 50 {t[2]} {t[3]}")
                        broadcast(f"S:TEMP {TEMP_CHILD[key][0]} {thermo[key]:.3f}\r\n")
                    elif v == "THERMOP":
                        thermo["mode"] = t[2].capitalize(); r(f"R:THERMOP 50 {t[2]}")
                        broadcast(f"S:THERMOP 50 {t[2]}\r\n")
                    else:
                        thermo["fan"] = "On" if t[2] == "ON" else "Off"; r(f"R:THERMFAN 50 {t[2]}")
                        broadcast(f"S:THERMFAN 50 {t[2]}\r\n")
                elif v == "VERSION": r("R:VERSION 3.6.0.7")
                else: r(f"R:ERROR:6 Syntax Error")
        except OSError:
            pass
        finally:
            with lock:
                clients.remove(self.wfile)
                log.write(f"CONN closed ({len(clients)} now)\n")

class TS(socketserver.ThreadingTCPServer):
    allow_reuse_address = True; daemon_threads = True

class Silent(socketserver.BaseRequestHandler):
    def handle(self): time.sleep(3600)

silent = {int(p) for a in sys.argv if a.startswith("--silent=") for p in a.split("=", 1)[1].split(",") if p}

import ssl, os
for port, h in ((2001, ACI), (3001, Host)):
    if port in silent: h = Silent
    threading.Thread(target=TS(("0.0.0.0", port), h).serve_forever, daemon=True).start()
if "--tls" in sys.argv:
    # Like a real controller: TLS on 2010/3010 with a self-signed certificate.
    here = os.path.dirname(os.path.abspath(__file__))
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(os.path.join(here, "cert.pem"), os.path.join(here, "key.pem"))
    for port, h in ((2010, ACI), (3010, Host)):
        if port in silent:
            threading.Thread(target=TS(("0.0.0.0", port), Silent).serve_forever, daemon=True).start()
            continue
        srv = TS(("0.0.0.0", port), h)
        srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
log.write("fake controller ready\n")
while True: time.sleep(3600)
