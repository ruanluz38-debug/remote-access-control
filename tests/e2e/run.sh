#!/usr/bin/env bash
# Roda dentro do emulador (android-emulator-runner). Opera o celular como uma pessoa faria:
# instala o APK, conecta ao servidor, mostra o código, toca em Permitir e confirma no diálogo do Android.
set -u
D="$E2E_DIR"; UI="python3 tests/e2e/ui.py"
log() { echo "[celular] $*" | tee -a "$D/celular.txt"; }
shot() { adb exec-out screencap -p > "$D/$1"; }

adb install -r out/RemoteAccessControl.apk >/dev/null && log "APK instalado"
adb shell pm grant com.rac.remoteaccess android.permission.POST_NOTIFICATIONS || true
adb shell settings put global window_animation_scale 0
adb shell am start -W -n com.rac.remoteaccess/.MainActivity >/dev/null
sleep 3

# Endereço do servidor de teste (túnel wss)
$UI edit 0 >/dev/null
adb shell input keyevent KEYCODE_MOVE_END
adb shell input keyevent $(printf 'KEYCODE_DEL %.0s' $(seq 1 60))
adb shell input text "$DEVICE_WSS"
$UI edit 1 >/dev/null
adb shell input keyevent KEYCODE_MOVE_END
adb shell input keyevent $(printf 'KEYCODE_DEL %.0s' $(seq 1 40))
adb shell input text "Celular_de_teste"
adb shell input keyevent KEYCODE_BACK
$UI tap '^conectar$' 10 >/dev/null && log "Conectar tocado"

CODE=$($UI text '^[A-HJ-NP-Z2-9]{6}$' 60) || { log "código não apareceu"; shot erro-celular.png; adb logcat -d | grep -i -E "rac|webrtc|AndroidRuntime" | tail -80 > "$D/logcat.txt"; exit 1; }
log "código de pareamento: $CODE"
shot celular-codigo.png
echo "$CODE" > "$D/paircode"

for i in $(seq 1 60); do [ -f "$D/requested" ] && break; sleep 1; done
log "painel pediu a tela"
$UI find 'VER A TELA' 30 >/dev/null && shot celular-consentimento.png
$UI tap '^permitir$' 30 >/dev/null && log "Permitir tocado"

# Diálogo oficial do Android (MediaProjection)
sleep 2; shot celular-dialogo-android.png
$UI tap '^(start|start now|iniciar|iniciar agora|share screen|compartilhar tela)$' 30 >/dev/null && log "Confirmado no diálogo do Android"

for i in $(seq 1 120); do [ -f "$D/streaming" ] && break; [ -f "$D/panel-done" ] && break; sleep 1; done
[ -f "$D/streaming" ] && log "painel confirmou vídeo chegando"
shot celular-transmitindo.png

# Mexe na tela para provar que a imagem é atualizada ao vivo
adb shell input keyevent KEYCODE_HOME; sleep 2
adb shell am start -a android.settings.SETTINGS >/dev/null; sleep 3
touch "$D/moved"
shot celular-durante.png

for i in $(seq 1 60); do [ -f "$D/panel-done" ] && break; sleep 1; done
sleep 2
adb shell dumpsys activity services com.rac.remoteaccess | grep -i -E "foregroundServiceType|isForeground" | head -5 > "$D/servico.txt" || true
adb shell cmd notification list 2>/dev/null | head -20 >> "$D/servico.txt" || true
adb shell am start -n com.rac.remoteaccess/.MainActivity >/dev/null; sleep 2
shot celular-final.png
adb logcat -d -b crash > "$D/crash.txt" || true
adb logcat -d | grep -i -E "com.rac|org.webrtc|MediaProjection|AndroidRuntime" | tail -200 > "$D/logcat.txt" || true
log "fim: $(cat "$D/panel-done" 2>/dev/null)"
[ "$(cat "$D/panel-done" 2>/dev/null)" = "OK" ]
