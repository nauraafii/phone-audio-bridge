"""Run the real CLI with isolated state and fake audio/device commands."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class CliTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.state = self.root / 'phone-audio-bridge'
        self.state.mkdir()
        self.cli = self.root / 'scripts/phone-audio.sh'
        shutil.copytree(ROOT / 'scripts', self.cli.parent)
        (self.root / 'build').mkdir()
        (self.root / 'build/receiver.dex').write_text('mock')
        self.env = dict(os.environ, HOME=tmp.name, XDG_RUNTIME_DIR=tmp.name,
                        XDG_CONFIG_HOME=tmp.name+'/config', PATH=tmp.name+':/usr/bin:/bin',
                        PA_PIN='testonly')
        mock = self.root / 'mock'
        mock.write_text("""#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
r=Path(os.environ['HOME'])
cmd=Path(sys.argv[0]).name
args=sys.argv[1:]
with (r/'trace').open('a') as f: print(cmd,*args,file=f)
if cmd=='adb':
    if args==['devices']: print('attached\\nfake device')
    else: sys.exit(1)
if cmd!='pactl': sys.exit(0)
d=json.loads((r/'audio').read_text())
if args[0]=='get-default-sink': print(d['default'])
elif args[0]=='set-default-sink': d['default']=args[1]
elif args[0]=='move-sink-input':
    d['inputs'][args[1]]=d['names'].index(args[2])
elif args[-1]=='list':
    sinks=[dict(index=i,name=n,active_port=None,properties={'device.api':'alsa'},
        ports=[dict(name='analog-output-speaker',type='Speaker',availability='available')] if i==0 else [])
        for i,n in enumerate(d['names'])]
    print(json.dumps(dict(sinks=sinks,sink_inputs=[dict(index=int(i),sink=s,properties={'object.serial':i}) for i,s in d['inputs'].items()])))
elif args[-1]=='sink-inputs':
    print(json.dumps([dict(index=int(i),sink=s,properties={'object.serial':i}) for i,s in d['inputs'].items()]))
elif args[0]=='load-module': print(99)
elif args[-1]=='modules': print('99 module-null-sink sink_name=phone_audio')
(r/'audio').write_text(json.dumps(d))
""")
        mock.chmod(0o755)
        for cmd in ('pactl','adb','pw-record','notify-send','pkill','pgrep','build/sender'):
            (self.root / cmd).symlink_to(mock)
        self.audio = self.root / 'audio'
        self.save(default='laptop', names=['laptop','hdmi','phone_audio'], inputs={'21':0,'22':1})

    def save(self, **values):
        old = json.loads(self.audio.read_text()) if self.audio.exists() else {}
        self.audio.write_text(json.dumps(dict(old, **values)))

    def call(self, *args, **kw):
        return subprocess.run([self.cli,*args], env=self.env, text=True, capture_output=True,
                              timeout=25, **kw)

    def event(self, name, seq, session='42'):
        result = self.call('_on-event',name,session,str(seq))
        self.assertEqual(result.returncode,0,result.stderr)
        return json.loads(self.audio.read_text())

    def connect(self):
        (self.state/'state').write_text('session=42\nmode=wifi\nprev_sink=hdmi\n')
        self.assertEqual(self.event('connect',1)['inputs'],{'21':2,'22':1})

    def test_restore(self):
        self.connect()
        self.assertEqual(self.event('disconnect',2)['inputs'],{'21':0,'22':1})
        self.assertEqual(self.event('connect',1)['default'],'laptop')
        self.assertEqual(self.event('connect',3,'41')['default'],'laptop')

    def test_manual(self):
        self.connect()
        self.save(default='hdmi',inputs={'21':1,'22':1,'23':2})
        self.assertEqual(self.event('disconnect',2)['inputs'],{'21':1,'22':1,'23':1})

    def test_fallback(self):
        self.save(names=['laptop','hdmi','phone_audio','headset'],default='headset',inputs={'21':3,'22':1})
        self.connect()
        self.save(names=['laptop','hdmi','phone_audio'])
        self.assertEqual(self.event('disconnect',2)['default'],'laptop')
        self.assertIn('notify-send',(self.root/'trace').read_text())

    def test_no_session(self):
        self.assertEqual(self.call('stop').returncode,0)
        self.assertFalse((self.root/'trace').exists())

    def test_usb_push_failure(self):
        self.assertNotEqual(self.call('usb').returncode,0)
        self.assertNotIn('set-default-sink',(self.root/'trace').read_text())
        self.assertFalse((self.state/'state').exists())

    def test_menu_uses_script_on_disk(self):
        # Replace the CLI while the original Bash menu is waiting for input.
        with subprocess.Popen([self.cli,'menu'], env=self.env, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as menu:
            prompt = ''
            while not prompt.endswith('select > '):
                char = menu.stdout.read(1)
                self.assertTrue(char)
                prompt += char
            self.cli.write_text('#!/bin/bash\necho "disk $*" >> "$HOME/trace"\n')
            menu.communicate('1\n2\n0\n',timeout=15)
        self.assertEqual([line for line in (self.root/'trace').read_text().splitlines()
                          if line.startswith('disk ')], ['disk wifi --bg','disk usb --bg'])

    def test_stale_session(self):
        (self.state/'state').write_text('session=42\npgid=99999999\nmode=wifi\nmodule_id=99\n')
        result = self.call('stop')
        self.assertEqual(result.returncode,0,result.stderr)
        trace = (self.root/'trace').read_text()
        self.assertIn('unload-module 99',trace)
        self.assertNotIn('adb',trace)

    def test_missing_fallback(self):
        self.connect()
        self.save(names=['other','hdmi','phone_audio'])
        # No safe fallback exists. Teardown must still remove the owned module.
        with (self.state/'state').open('a') as state:
            state.write('module_id=99\n')
        mock = self.root/'mock'
        mock.write_text(mock.read_text().replace("if i==0", "if False"))
        self.assertNotEqual(self.call('stop').returncode,0)
        self.assertIn('unload-module 99',(self.root/'trace').read_text())
        self.assertFalse((self.state/'state').exists())

    def test_usb_receiver_failure(self):
        mock = self.root/'mock'
        mock.write_text(mock.read_text().replace('    else: sys.exit(1)', """    elif 'push' in args: pass
    elif 'tcp:0' in args: print('32123')
    elif '--list' in args: print('fake tcp:32123 localabstract:phoneaudio')
    elif '--remove' in args: pass
    else: sys.exit(1)"""))
        self.assertNotEqual(self.call('usb').returncode,0)
        trace = (self.root/'trace').read_text()
        self.assertIn('adb -s fake forward --remove tcp:32123',trace)
        self.assertNotIn('set-default-sink',trace)
        self.assertFalse((self.state/'state').exists())

    def test_usb_unplug_restores_owned_stream(self):
        mock = self.root/'mock'
        mock.write_text(mock.read_text().replace("if cmd=='adb':", """import time
if cmd in ('pw-record','sender'):
    if cmd=='sender': print('sender[usb]: connected',file=sys.stderr,flush=True)
    time.sleep(30)
    sys.exit()
if cmd=='adb':""").replace('    else: sys.exit(1)', """    elif 'push' in args: pass
    elif 'tcp:0' in args: print('32123')
    elif '--list' in args: print('fake tcp:32123 localabstract:phoneaudio')
    elif '--remove' in args: pass
    elif 'shell' in args:
        print('PHONE_AUDIO_READY',flush=True)
        for _ in range(500):
            if (r/'unplug').exists(): break
            time.sleep(.05)
    else: sys.exit(1)"""))
        import time
        try:
            result = self.call('usb')
            self.assertEqual(result.returncode,0,result.stderr)
            self.assertEqual(json.loads(self.audio.read_text())['inputs'],{'21':2,'22':1})
            (self.root/'unplug').touch()
            for _ in range(200):
                if not (self.state/'state').exists():
                    break
                time.sleep(.05)
            self.assertFalse((self.state/'state').exists())
            self.assertEqual(json.loads(self.audio.read_text())['inputs'],{'21':0,'22':1})
        finally:
            self.call('stop')
