/**
 * IA GG — Cloudflare Workers AI Backend Proxy
 *
 * Segurança:
 * - Nunca guarda ou expõe CLOUDFLARE_API_TOKEN ou CLOUDFLARE_ACCOUNT_ID no APK ou nas respostas.
 * - O token da Cloudflare deve ter apenas permissões mínimas de Workers AI (Read/Write).
 * - Suporta token opcional WORKER_CLIENT_TOKEN (Authorization: Bearer <token>).
 * - Aplica validação estrita de URL/modelo, limite de tamanho, timeout e rate limiting por IP.
 * - Consulta modelos reais diretamente na API da Cloudflare (nunca inventa modelos).
 */

const CF_API_BASE = "https://api.cloudflare.com/client/v4";
const MODEL_ID_REGEX = /^@[a-z0-9_-]+\/[a-z0-9_.\-\/]+$/i;
const RATE_BUCKETS = new Map();

function jsonResponse(body, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
      ...extraHeaders,
    },
  });
}

function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function checkClientAuth(request, env) {
  const required = (env.WORKER_CLIENT_TOKEN || "").trim();
  if (!required) return true; // Token de cliente opcional
  const header = request.headers.get("Authorization") || "";
  const match = header.match(/^Bearer\s+(.+)$/i);
  if (!match) return false;
  return timingSafeEqual(match[1].trim(), required);
}

function checkRateLimit(request, env) {
  const maxPerMin = Math.max(5, Math.min(120, Number(env.MAX_REQUESTS_PER_MINUTE || 30)));
  const ip = request.headers.get("CF-Connecting-IP") || "unknown";
  const now = Date.now();
  const windowMs = 60_000;
  const entry = RATE_BUCKETS.get(ip);
  if (!entry || now > entry.resetAt) {
    if (RATE_BUCKETS.size > 2000) {
      for (const [k, v] of RATE_BUCKETS) {
        if (now > v.resetAt) RATE_BUCKETS.delete(k);
      }
    }
    RATE_BUCKETS.set(ip, { count: 1, resetAt: now + windowMs });
    return true;
  }
  if (entry.count >= maxPerMin) return false;
  entry.count += 1;
  return true;
}

function classifyCfError(status, detail) {
  const lower = String(detail || "").toLowerCase();
  if (status === 401 || status === 403 || lower.includes("authentication") || lower.includes("invalid token")) {
    return "auth_error";
  }
  if (status === 429 || lower.includes("rate limit") || lower.includes("quota") || lower.includes("neurons")) {
    return "rate_limited";
  }
  return "unavailable";
}

function sanitizeCfMessage(raw) {
  return String(raw || "")
    .replace(/Bearer\s+[A-Za-z0-9._\-]+/gi, "Bearer [OCULTO]")
    .replace(/cf_[A-Za-z0-9_\-]{12,}/gi, "[OCULTO]")
    .slice(0, 180);
}

function getBackendConfig(env) {
  const accountId = (env.CLOUDFLARE_ACCOUNT_ID || "").trim();
  const apiToken = (env.CLOUDFLARE_API_TOKEN || "").trim();
  const defaultModel = (env.DEFAULT_MODEL || "@cf/meta/llama-3.1-8b-instruct").trim();
  return { accountId, apiToken, defaultModel };
}

async function fetchWithTimeout(url, options, timeoutMs = 25_000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    return await fetch(url, { ...options, signal: controller.signal });
  } finally {
    clearTimeout(timer);
  }
}

async function handleHealth(env) {
  const { accountId, apiToken, defaultModel } = getBackendConfig(env);
  if (!accountId || !apiToken) {
    return jsonResponse(
      {
        status: "not_configured",
        connected: false,
        message: "Configura os segredos CLOUDFLARE_ACCOUNT_ID e CLOUDFLARE_API_TOKEN no Worker.",
        default_model: defaultModel,
      },
      503
    );
  }
  const start = Date.now();
  try {
    const res = await fetchWithTimeout(
      `${CF_API_BASE}/accounts/${encodeURIComponent(accountId)}/ai/models/search?per_page=1`,
      {
        method: "GET",
        headers: { Authorization: `Bearer ${apiToken}` },
      },
      10_000
    );
    const latency = Date.now() - start;
    if (!res.ok) {
      const bodyText = await res.text().catch(() => "");
      const statusCode = classifyCfError(res.status, bodyText);
      const msg =
        statusCode === "auth_error"
          ? "Token Cloudflare inválido ou sem permissão Workers AI."
          : statusCode === "rate_limited"
            ? "Limite de utilização da Cloudflare atingido."
            : `Serviço Cloudflare indisponível (HTTP ${res.status}).`;
      return jsonResponse({ status: statusCode, connected: false, message: msg, latency_ms: latency }, res.status);
    }
    return jsonResponse({
      status: "connected",
      connected: true,
      message: "Ligado ao Cloudflare Workers AI.",
      latency_ms: latency,
      default_model: defaultModel,
    });
  } catch (err) {
    const isTimeout = err && err.name === "AbortError";
    return jsonResponse(
      {
        status: "unavailable",
        connected: false,
        message: isTimeout
          ? "Tempo limite ao contactar a API da Cloudflare."
          : "Falha de rede ao contactar a API da Cloudflare.",
      },
      504
    );
  }
}

async function fetchModelsByTask(accountId, apiToken, task) {
  const models = [];
  let page = 1;
  while (page <= 5) {
    const params = new URLSearchParams({ per_page: "100", page: String(page) });
    if (task) params.set("task", task);
    const res = await fetchWithTimeout(
      `${CF_API_BASE}/accounts/${encodeURIComponent(accountId)}/ai/models/search?${params.toString()}`,
      {
        method: "GET",
        headers: { Authorization: `Bearer ${apiToken}` },
      },
      15_000
    );
    if (!res.ok) {
      const body = await res.text().catch(() => "");
      return { ok: false, httpStatus: res.status, error: sanitizeCfMessage(body) };
    }
    const data = await res.json();
    const list = Array.isArray(data?.result) ? data.result : [];
    for (const item of list) {
      const id = String(item?.name || "").trim();
      if (!id || !MODEL_ID_REGEX.test(id)) continue;
      const taskName = String(item?.task?.name || task || "").trim();
      const lowerTask = taskName.toLowerCase();
      models.push({
        id,
        name: id,
        task: taskName,
        description: sanitizeCfMessage(item?.description || ""),
        supports_text: lowerTask.includes("text generation") || lowerTask.includes("chat"),
        supports_tts: lowerTask.includes("text-to-speech") || lowerTask.includes("speech synthesis"),
      });
    }
    const totalPages = Number(data?.result_info?.total_pages || 1);
    if (page >= totalPages || list.length === 0) break;
    page += 1;
  }
  return { ok: true, models };
}

async function handleModels(request, env) {
  const { accountId, apiToken } = getBackendConfig(env);
  if (!accountId || !apiToken) {
    return jsonResponse(
      { status: "not_configured", error: "Segredos Cloudflare em falta no Worker.", models: [] },
      503
    );
  }
  const url = new URL(request.url);
  const includeTts = url.searchParams.get("include_tts") === "1";

  try {
    const textRes = await fetchModelsByTask(accountId, apiToken, "Text Generation");
    if (!textRes.ok) {
      const status = classifyCfError(textRes.httpStatus, textRes.error);
      return jsonResponse(
        { status, error: `Falha ao listar modelos Cloudflare (HTTP ${textRes.httpStatus}).`, models: [] },
        textRes.httpStatus
      );
    }
    const map = new Map();
    for (const m of textRes.models) map.set(m.id, m);

    if (includeTts) {
      const ttsRes = await fetchModelsByTask(accountId, apiToken, "Text-to-Speech");
      if (ttsRes.ok) {
        for (const m of ttsRes.models) map.set(m.id, m);
      }
    }
    const models = Array.from(map.values()).sort((a, b) => a.id.localeCompare(b.id));
    return jsonResponse({ status: "connected", count: models.length, models });
  } catch (err) {
    const isTimeout = err && err.name === "AbortError";
    return jsonResponse(
      {
        status: "unavailable",
        error: isTimeout ? "Tempo limite ao consultar modelos Cloudflare." : "Erro de rede ao consultar modelos.",
        models: [],
      },
      504
    );
  }
}

async function handleChat(request, env) {
  const { accountId, apiToken, defaultModel } = getBackendConfig(env);
  if (!accountId || !apiToken) {
    return jsonResponse(
      { status: "not_configured", error: "Segredos Cloudflare em falta no Worker." },
      503
    );
  }

  const maxBytes = Math.max(4096, Number(env.MAX_BODY_BYTES || 65536));
  const rawBody = await request.text();
  if (rawBody.length > maxBytes) {
    return jsonResponse({ status: "bad_request", error: "Pedido excede o limite de tamanho." }, 413);
  }

  let body;
  try {
    body = JSON.parse(rawBody);
  } catch {
    return jsonResponse({ status: "bad_request", error: "JSON inválido." }, 400);
  }

  const requestedModel = String(body?.model || defaultModel || "").trim();
  if (!MODEL_ID_REGEX.test(requestedModel)) {
    return jsonResponse({ status: "bad_request", error: "ID de modelo Cloudflare inválido." }, 400);
  }

  const systemPrompt = String(body?.system_prompt || "").slice(0, 12_000);
  const userPrompt = String(body?.user_prompt || "").slice(0, 16_000);
  if (!userPrompt.trim()) {
    return jsonResponse({ status: "bad_request", error: "user_prompt obrigatório." }, 400);
  }

  const wantsStream = body?.stream === true;
  const maxTokens = Math.max(16, Math.min(2048, Number(body?.max_tokens || 1200)));
  const temperature = Math.max(0, Math.min(1.5, Number(body?.temperature ?? 0.15)));

  const messages = [];
  if (systemPrompt.trim()) messages.push({ role: "system", content: systemPrompt });
  messages.push({ role: "user", content: userPrompt });

  const cfUrl = `${CF_API_BASE}/accounts/${encodeURIComponent(accountId)}/ai/run/${requestedModel}`;
  const start = Date.now();
  try {
    const cfRes = await fetchWithTimeout(
      cfUrl,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${apiToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          messages,
          max_tokens: maxTokens,
          temperature,
          stream: wantsStream,
        }),
      },
      28_000
    );

    if (!cfRes.ok) {
      const errText = await cfRes.text().catch(() => "");
      const status = classifyCfError(cfRes.status, errText);
      const message =
        status === "auth_error"
          ? "Erro de autenticação na Cloudflare. Verifica o API Token do Worker."
          : status === "rate_limited"
            ? "Limite de pedidos/neurons da Cloudflare atingido."
            : `Modelo ou serviço Cloudflare indisponível (HTTP ${cfRes.status}): ${sanitizeCfMessage(errText)}`;
      return jsonResponse({ status, error: message, model: requestedModel }, cfRes.status);
    }

    const contentType = cfRes.headers.get("Content-Type") || "";
    if (wantsStream && contentType.includes("text/event-stream") && cfRes.body) {
      return new Response(cfRes.body, {
        status: 200,
        headers: {
          "Content-Type": "text/event-stream; charset=utf-8",
          "Cache-Control": "no-store",
          "X-Content-Type-Options": "nosniff",
        },
      });
    }

    const data = await cfRes.json();
    const replyRaw =
      typeof data?.result?.response === "string"
        ? data.result.response
        : typeof data?.result?.choices?.[0]?.message?.content === "string"
          ? data.result.choices[0].message.content
          : "";
    if (!replyRaw.trim()) {
      return jsonResponse(
        { status: "unavailable", error: "O modelo Cloudflare devolveu uma resposta vazia.", model: requestedModel },
        502
      );
    }
    return jsonResponse({
      status: "connected",
      model: requestedModel,
      latency_ms: Date.now() - start,
      reply_raw: replyRaw,
    });
  } catch (err) {
    const isTimeout = err && err.name === "AbortError";
    return jsonResponse(
      {
        status: "unavailable",
        error: isTimeout
          ? "Tempo limite excedido ao executar o modelo Cloudflare."
          : "Erro de rede ao executar o modelo Cloudflare.",
        model: requestedModel,
      },
      504
    );
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, "") || "/";

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204 });
    }

    if (!checkRateLimit(request, env)) {
      return jsonResponse({ status: "rate_limited", error: "Demasiados pedidos. Aguarda um momento." }, 429);
    }

    if (!checkClientAuth(request, env)) {
      return jsonResponse({ status: "auth_error", error: "Token de acesso ao Worker inválido." }, 401);
    }

    if (request.method === "GET" && (path === "/" || path === "/health")) {
      return handleHealth(env);
    }
    if (request.method === "GET" && path === "/models") {
      return handleModels(request, env);
    }
    if (request.method === "POST" && path === "/chat") {
      return handleChat(request, env);
    }

    return jsonResponse({ status: "not_found", error: "Endpoint não encontrado." }, 404);
  },
};
