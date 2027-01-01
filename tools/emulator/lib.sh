# Helpers for driving ColdSol on the emulator.
S=/tmp/claude-1000/-home-ye/c5672c08-d0bd-4ecc-b054-c21647f922a6/scratchpad
ADB=$HOME/Android/Sdk/platform-tools/adb
U="python3 $S/scripts/ui.py"
export PATH=$S/node/node-v20.18.1-linux-x64/bin:$PATH
NM=$S/interop/node_modules; KR=$S/solkeyring/package/dist/sol-keyring.cjs.development.js
ZX=$(find ~/.gradle/caches -name "core-3.5.3.jar" | head -1); JAVA=$(ls -d ~/.local/jdk/jdk-17*)/bin/java
up() { for i in 1 2 3; do $ADB shell input swipe 540 1900 540 200 200; done; sleep 1; }
top() { for i in 1 2 3; do $ADB shell input swipe 540 400 540 1900 200; done; sleep 1; }
tap_edit() { python3 - "$1" <<'PY'
import subprocess,re,sys,os,xml.etree.ElementTree as ET
adb=os.path.expanduser("~/Android/Sdk/platform-tools/adb"); idx=int(sys.argv[1])
subprocess.run([adb,"shell","uiautomator","dump","/sdcard/ui.xml"],capture_output=True)
root=ET.fromstring(subprocess.run([adb,"exec-out","cat","/sdcard/ui.xml"],capture_output=True,text=True).stdout)
e=[list(map(int,re.findall(r"\d+",n.get("bounds")))) for n in root.iter("node") if n.get("class")=="android.widget.EditText"]
b=e[idx]; subprocess.run([adb,"shell","input","tap",str((b[0]+b[2])//2),str((b[1]+b[3])//2)])
PY
}
pin() { sleep 3; $U type 1234; $U key 66; sleep 3; }
import_abandon() { # $1 = wallet name
  $U tap "Import recovery words" >/dev/null; $U wait "Recovery words" 10 >/dev/null; tap_edit 0
  for i in 1 2 3; do $U type "abandon abandon "; done; for i in 1 2 3 4 5; do $U type "abandon "; done; $U type "about"; $U key 111; sleep 1
  $U tap "Next" >/dev/null; $U wait "HAgk" 15 >/dev/null; tap_edit 0
  $ADB shell "for i in \$(seq 1 12); do input keyevent 67; done"; $U type "$1"; $U key 111; sleep 1
  $U tap "Encrypt and save" >/dev/null; pin
}
capture_sync() { # decodes the connect QR on screen into $S/frames/parts.txt
  rm -f $S/frames/f*.png; for i in $(seq -w 1 24); do $ADB exec-out screencap -p > $S/frames/f$i.png; done
  $JAVA -cp $ZX:$S/qrdec QrDecode $S/frames/f*.png > $S/frames/parts.txt 2>/dev/null
}
inject() { # $1 = kind
  node $S/scripts/gen_request.js $NM $KR $S/frames $1 2>&1 | grep -v bigint >/dev/null
  $ADB shell am start -n org.coldsol.signer/.ui.MainActivity --esa ur_parts "$(cat $S/frames/request.parts)" >/dev/null 2>&1; sleep 3
}
sign_and_verify() {
  up; $U tap "Authenticate and sign" >/dev/null; pin; $U wait "Signed" 10 >/dev/null; sleep 1
  $ADB exec-out screencap -p > $S/frames/sig.png; $JAVA -cp $ZX:$S/qrdec QrDecode $S/frames/sig.png > $S/frames/sig.txt
  node $S/scripts/verify_sig.js $NM $S/frames 2>&1 | grep valid; $U tap "Done" 1 >/dev/null
}
