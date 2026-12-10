# Remote Access Control (v2 — WebRTC)

App Android (Kotlin) + painel web para acessar câmera e microfone de celulares **autorizados pelo dono**, com consentimento a cada solicitação.

```
android/      → projeto Android Studio (Kotlin, WebRTC, OkHttp)
panel/        → painel web (HTML estático — publicado na Vercel)
server/       → servidor de sinalização Node.js (Render)
render.yaml   → configuração pronta para o Render
```

## Arquitetura
- **Painel (Vercel):** interface; recebe o vídeo/áudio direto do celular.
- **Sinalização (Render):** pareamento, pedidos, consentimento, histórico e troca das mensagens WebRTC. Não recebe mídia.
- **Mídia (WebRTC):** vídeo 720p até 30 fps (H.264/VP8) e áudio Opus, criptografados com DTLS-SRTP, ponta a ponta entre o celular e o navegador.

## 1. Servidor de sinalização no Render (grátis)
1. Crie uma conta em https://render.com e envie este projeto para um repositório no GitHub.
2. No Render: **New → Blueprint** → escolha o repositório (ele lê o `render.yaml`).
3. Quando pedir `ADMIN_PASSWORD`, informe a senha de administrador.
4. Ao terminar, você recebe um endereço como `https://rac-sinalizacao.onrender.com`.

(Alternativa sem Render, para testar: `cd server && npm install && ADMIN_PASSWORD=... npm start` + `cloudflared tunnel --url http://localhost:8080`.)

No plano grátis o Render "dorme" após 15 min parado; a primeira conexão leva ~50 s.

### TURN (recomendado para 4G/5G)
Algumas redes móveis bloqueiam a conexão direta. Crie um TURN grátis (ex.: https://www.metered.ca/stun-turn ou Cloudflare Calls TURN) e adicione no Render:
`TURN_URL=turn:xxx:443?transport=tcp,turn:xxx:80` · `TURN_USER=...` · `TURN_PASS=...`

## 2. Painel
Abra o painel na Vercel, informe o endereço do servidor (`https://…onrender.com`) e a senha.
Dica: dá para abrir já com o servidor preenchido: `https://SEU-PAINEL.vercel.app/?server=https://…onrender.com`.

## 3. APK
1. Android Studio → *File → Open* → pasta `android/`, aguarde o Gradle sincronizar.
2. *Build → Build App Bundle(s) / APK(s) → Build APK(s)* → `android/app/build/outputs/apk/debug/app-debug.apk`.
3. Instale: `adb install app-debug.apk` ou envie o arquivo ao celular (permita "instalar apps desconhecidos").
Requer Android 8.0+.

## 4. Uso
1. No app: endereço `wss://rac-sinalizacao.onrender.com` (mesmo servidor, trocando `https` por `wss`), nome → **Conectar**.
2. Digite no painel o código mostrado no celular → **Parear**.
3. No painel: **Frontal / Traseira / Microfone** → no celular toque **Permitir**.
4. Parar: no painel, na notificação ou no app. Revogar remove o aparelho.

## Segurança
- Consentimento no aparelho a cada pedido; expira em 60 s; tela de autorização exige celular desbloqueado.
- Indicador permanente (notificação + faixa vermelha + indicador do Android) durante a captura.
- Captura para se a conexão cair ou se o painel fechar.
- Sinalização só via TLS (wss/https); mídia DTLS-SRTP; o servidor só encaminha mensagens ao painel que fez o pedido aceito.
- Token do aparelho guardado como hash; painel com senha, bloqueio após 5 erros, sessão de 12 h.
- Revogação apaga as credenciais do aparelho.

## Observação
Fabricantes com economia de bateria agressiva podem derrubar a conexão em segundo plano: em *Bateria*, deixe o app **Sem restrições**.
