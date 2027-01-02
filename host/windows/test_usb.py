"""Run USB startup, PCM framing and cleanup through a fake adb.exe."""
import os, pathlib, shutil, signal, struct, subprocess, sys, tempfile, time
exe, fake = map(pathlib.Path, sys.argv[1:])
with tempfile.TemporaryDirectory() as t:
    root=pathlib.Path(t); shutil.copy(exe,root/'phone-audio.exe'); shutil.copy(fake,root/'adb.exe'); (root/'receiver.dex').write_bytes(b'test')
    env=dict(os.environ,PATH=str(root)+os.pathsep+os.environ['PATH'],PAB_FAKE_ADB_ROOT=str(root),PAB_TEST_SOURCE='tone')
    def run(fail=False):
        e=dict(env)
        if fail: e['PAB_FAKE_FAIL_READY']='1'
        p=subprocess.Popen([str(root/'phone-audio.exe'),'usb','--serial','fake123'],env=e,stdout=subprocess.PIPE,stderr=subprocess.PIPE,creationflags=subprocess.CREATE_NEW_PROCESS_GROUP)
        if fail:
            p.communicate(timeout=20); assert p.returncode!=0
        else:
            deadline=time.monotonic()+12
            while time.monotonic()<deadline and not ((root/'pcm').exists() and (root/'pcm').stat().st_size>=1936):
                assert p.poll() is None, p.stderr.read(); time.sleep(.05)
            assert (root/'pcm').exists() and (root/'pcm').stat().st_size>=1936
            p.send_signal(signal.CTRL_BREAK_EVENT); out,err=p.communicate(timeout=15); assert p.returncode==0,err
            data=(root/'pcm').read_bytes(); h=struct.unpack('<HBBIIHH',data[:16]); assert h[:3]==(0x5042,2,0) and h[5:]==(1920,480)
        assert (root/'removed').exists(); (root/'removed').unlink()
    run(); run(True)
    calls=(root/'calls').read_text(); assert 'forward --remove tcp:' in calls and 'tr ' in calls
print('Windows simulated USB: PASS')
