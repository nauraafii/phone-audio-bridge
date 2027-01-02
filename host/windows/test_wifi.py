"""Windows entry-point test with a deterministic source and a real UDP receiver."""
import os, re, select, signal, socket, struct, subprocess, sys, tempfile, time
exe, decoder = sys.argv[1:]

def packet(sock, timeout=3):
    sock.settimeout(timeout)
    return sock.recvfrom(8192)[0]

def launch(source):
    env = dict(os.environ, PAB_TEST_SOURCE=source)
    p = subprocess.Popen([exe, 'wifi'], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                         text=True, env=env, creationflags=subprocess.CREATE_NEW_PROCESS_GROUP)
    line = p.stdout.readline()
    match = re.fullmatch(r'PIN: (\d{6})\s*', line)
    assert match, line
    return p, match.group(1)

def stop(p):
    if p.poll() is None:
        p.send_signal(signal.CTRL_BREAK_EVENT)
        try: p.wait(timeout=8)
        except subprocess.TimeoutExpired: p.kill(); p.wait(); raise
    assert p.returncode == 0, p.stderr.read()

def test_tone():
    p, pin = launch('tone')
    s = socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.bind(('127.0.0.1',0)); addr=('127.0.0.1',19850)
    try:
        s.sendto(b'PAB_SUB 000000\n' if pin!='000000' else b'PAB_SUB 000001\n',addr)
        assert packet(s)==b'PAB_DENY\n'
        s.sendto(('PAB_SUB '+pin+'\n').encode(),addr)
        assert packet(s)==b'PAB_ACK\n'
        msg=packet(s); hdr=struct.unpack('<HBBIIHH',msg[:16]); assert hdr[:3]==(0x5042,2,1) and hdr[5]==len(msg)-16 and hdr[6]==960
        with tempfile.NamedTemporaryFile(delete=False) as f: f.write(msg[16:]); name=f.name
        try: subprocess.run([decoder,name],check=True)
        finally: os.unlink(name)
        s.sendto(b'PAB_BYE\n',addr)
    finally: stop(p); s.close()

def test_idle():
    p, pin = launch('none'); s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.bind(('127.0.0.1',0)); addr=('127.0.0.1',19850)
    try:
        time.sleep(1.7); s.sendto(('PAB_SUB '+pin+'\n').encode(),addr); assert packet(s)==b'PAB_ACK\n'
        assert struct.unpack('<HBBIIHH',packet(s)[:16])[2]==4
        assert struct.unpack('<HBBIIHH',packet(s,2)[:16])[2]==2
        # A ping from a different port must not prolong the authenticated peer.
        other=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
        deadline=time.monotonic()+7
        while time.monotonic()<deadline: other.sendto(b'PAB_PING\n',addr); time.sleep(.3)
        other.close()
        while select.select([s],[],[],0)[0]: packet(s)
        s.settimeout(1.3)
        try: s.recv(8192); raise AssertionError('expired client still received data')
        except socket.timeout: pass
        s.sendto(('PAB_SUB '+pin+'\n').encode(),addr); assert packet(s)==b'PAB_ACK\n'; packet(s)
        p.send_signal(signal.CTRL_BREAK_EVENT)
        byes=[]
        while len(byes)<3: byes.append(packet(s,3))
        assert byes==[b'PAB_HOST_BYE\n']*3
    finally: stop(p); s.close()

test_tone(); test_idle(); print('Windows Wi-Fi synthetic integration: PASS')
