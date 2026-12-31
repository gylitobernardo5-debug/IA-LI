# IA GG — Backend Cloudflare Workers AI

Este Worker atua como intermediário seguro entre o aplicativo Android **IA GG** e a API **Cloudflare Workers AI**.

## Segurança obrigatória
- **Nunca** coloque o `CLOUDFLARE_API_TOKEN` ou `CLOUDFLARE_ACCOUNT_ID` no APK Android, no código Kotlin ou no GitHub.
- Crie um API Token na Cloudflare apenas com as permissões mínimas: **Account → Workers AI → Read** e **Write**.

## Como publicar
1. Instale o Wrangler CLI (no seu computador): `npm install -g wrangler`
2. Inicie sessão: `wrangler login`
3. Entre na pasta `cloudflare-worker/` e configure os segredos:
   ```bash
   wrangler secret put CLOUDFLARE_ACCOUNT_ID
   wrangler secret put CLOUDFLARE_API_TOKEN
   # Opcional (recomendado para restringir acesso ao seu Worker):
   wrangler secret put WORKER_CLIENT_TOKEN
   ```
4. Publique o Worker:
   ```bash
   wrangler deploy
   ```
5. Copie o URL HTTPS devolvido (ex.: `https://ia-gg-cloudflare-worker.SEU-SUBDOMINIO.workers.dev`).
6. No aplicativo **IA GG**, abra **Motores → Cloudflare Workers AI**, cole o URL do Worker, (opcionalmente) guarde o `WORKER_CLIENT_TOKEN`, toque em **Testar ligação** e escolha um modelo real listado em **Atualizar catálogo**.

## Endpoints
- `GET /health` — verifica estado de configuração e ligação à Cloudflare.
- `GET /models?include_tts=1` — consulta os modelos reais disponíveis na sua conta Cloudflare.
- `POST /chat` — envia mensagens para o modelo escolhido (suporta streaming SSE quando disponível).
