// 千面 Persona — 自建账号同步 Worker
//
// 零知识设计：服务端只保存客户端加密后的密文 blob 与 token 的 SHA-256 哈希，
// 永远接触不到明文密码，也无法解密 blob。
// 客户端约定：token = hex(SHA-256("persona-sync-token:" + syncId + ":" + password))
//
// 协议：
//   GET    /                  健康检查
//   PUT    /v1/sync/{syncId}  上传（首次创建 / 覆盖更新）
//   GET    /v1/sync/{syncId}  下载（?meta=1 只返回更新时间/设备）
//   DELETE /v1/sync/{syncId}  删除记录与全部分片
// 鉴权：Header  Authorization: Bearer <token>（token 长度至少 32）

const SYNC_ID_RE = /^[A-Za-z0-9_-]{8,64}$/;
const MIN_TOKEN_LENGTH = 32;
// D1 单行上限约 2MB，blob 按片存储，每片不超过 900KB 字符。
const CHUNK_SIZE = 900_000;
// blob（base64 密文字符串）总长上限 16MB，超限返回 413。
const MAX_BLOB_LENGTH = 16 * 1024 * 1024;
// 请求体粗略上限（blob 上限 + JSON 包装余量），用于提前拒绝超大请求。
const MAX_BODY_LENGTH = MAX_BLOB_LENGTH + 64 * 1024;
const ALLOWED_DEVICES = new Set(["android", "desktop"]);

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, PUT, DELETE, OPTIONS",
  "Access-Control-Allow-Headers": "Authorization, Content-Type, X-Setup-Secret",
  "Access-Control-Max-Age": "86400",
};

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      ...CORS_HEADERS,
    },
  });
}

function errorResponse(error, status) {
  return jsonResponse({ error }, status);
}

async function sha256Hex(text) {
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(text),
  );
  return [...new Uint8Array(digest)]
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

// 等长字符串的恒定时间比较，避免哈希比对的时序侧信道。
function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

// 从 Authorization 头提取 Bearer token；缺失或太短返回 null。
function extractToken(request) {
  const header = request.headers.get("Authorization") || "";
  const match = /^Bearer\s+(.+)$/i.exec(header.trim());
  if (!match) return null;
  const token = match[1].trim();
  if (token.length < MIN_TOKEN_LENGTH) return null;
  return token;
}

async function getRecord(db, syncId) {
  return db
    .prepare(
      "SELECT sync_id, auth_hash, updated_at, device, chunk_count, created_at " +
        "FROM sync_records WHERE sync_id = ?",
    )
    .bind(syncId)
    .first();
}

async function handlePut(request, env, syncId, token) {
  const contentLength = Number(request.headers.get("Content-Length") || 0);
  if (contentLength > MAX_BODY_LENGTH) {
    return errorResponse("payload_too_large", 413);
  }

  let body;
  try {
    body = await request.json();
  } catch {
    return errorResponse("invalid_body", 400);
  }
  if (!body || typeof body !== "object") {
    return errorResponse("invalid_body", 400);
  }

  const { blob } = body;
  if (typeof blob !== "string" || blob.length === 0) {
    return errorResponse("invalid_body", 400);
  }
  if (blob.length > MAX_BLOB_LENGTH) {
    return errorResponse("payload_too_large", 413);
  }

  let updatedAt = body.updatedAt;
  if (updatedAt === undefined || updatedAt === null) {
    updatedAt = Date.now();
  } else if (
    typeof updatedAt !== "number" ||
    !Number.isFinite(updatedAt) ||
    updatedAt <= 0
  ) {
    return errorResponse("invalid_body", 400);
  }
  updatedAt = Math.trunc(updatedAt);

  let device = body.device;
  if (device === undefined || device === null || device === "") {
    device = "unknown";
  } else if (!ALLOWED_DEVICES.has(device)) {
    return errorResponse("invalid_body", 400);
  }

  const authHash = await sha256Hex(token);
  const existing = await getRecord(env.DB, syncId);

  if (existing) {
    if (!timingSafeEqual(existing.auth_hash, authHash)) {
      return errorResponse("unauthorized", 401);
    }
  } else if (env.SETUP_SECRET) {
    // 可选加固（默认关）：设置了 SETUP_SECRET 时，首次创建记录必须带
    // 匹配的 X-Setup-Secret 头，防止陌生人抢先占用 syncId。
    // 注意：当前千面 App 不发送此头，设了之后首次上传会被拒——默认不要设，
    // 详见 README。
    const provided = request.headers.get("X-Setup-Secret") || "";
    if (!timingSafeEqual(provided, String(env.SETUP_SECRET))) {
      return errorResponse("setup_secret_required", 403);
    }
  }

  // 分片
  const chunks = [];
  for (let i = 0; i < blob.length; i += CHUNK_SIZE) {
    chunks.push(blob.slice(i, i + CHUNK_SIZE));
  }

  const now = Date.now();
  const createdAt = existing ? existing.created_at : now;

  // 事务性替换：删旧分片 + 写记录 + 写新分片，D1 batch 原子执行，
  // 中途失败不会留下半新半旧的数据。
  const statements = [
    env.DB.prepare("DELETE FROM sync_chunks WHERE sync_id = ?").bind(syncId),
    env.DB.prepare(
      "INSERT INTO sync_records " +
        "(sync_id, auth_hash, updated_at, device, chunk_count, created_at) " +
        "VALUES (?, ?, ?, ?, ?, ?) " +
        "ON CONFLICT(sync_id) DO UPDATE SET " +
        "auth_hash = excluded.auth_hash, " +
        "updated_at = excluded.updated_at, " +
        "device = excluded.device, " +
        "chunk_count = excluded.chunk_count",
    ).bind(syncId, authHash, updatedAt, device, chunks.length, createdAt),
    ...chunks.map((data, idx) =>
      env.DB.prepare(
        "INSERT INTO sync_chunks (sync_id, idx, data) VALUES (?, ?, ?)",
      ).bind(syncId, idx, data),
    ),
  ];
  await env.DB.batch(statements);

  return jsonResponse({ ok: true, updatedAt });
}

async function handleGet(env, syncId, token, metaOnly) {
  const record = await getRecord(env.DB, syncId);
  if (!record) {
    return errorResponse("not_found", 404);
  }
  const authHash = await sha256Hex(token);
  if (!timingSafeEqual(record.auth_hash, authHash)) {
    return errorResponse("unauthorized", 401);
  }

  // ?meta=1：准实时轮询只查更新时间/设备，不下 blob（省流量）。
  if (metaOnly) {
    return jsonResponse({
      exists: true,
      updatedAt: record.updated_at,
      device: record.device,
    });
  }

  const { results } = await env.DB.prepare(
    "SELECT data FROM sync_chunks WHERE sync_id = ? ORDER BY idx ASC",
  )
    .bind(syncId)
    .all();
  const blob = (results || []).map((row) => row.data).join("");

  return jsonResponse({
    blob,
    updatedAt: record.updated_at,
    device: record.device,
  });
}

async function handleDelete(env, syncId, token) {
  const record = await getRecord(env.DB, syncId);
  if (!record) {
    return errorResponse("not_found", 404);
  }
  const authHash = await sha256Hex(token);
  if (!timingSafeEqual(record.auth_hash, authHash)) {
    return errorResponse("unauthorized", 401);
  }

  await env.DB.batch([
    env.DB.prepare("DELETE FROM sync_chunks WHERE sync_id = ?").bind(syncId),
    env.DB.prepare("DELETE FROM sync_records WHERE sync_id = ?").bind(syncId),
  ]);

  return jsonResponse({ ok: true });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }

    if (path === "/" || path === "") {
      if (request.method !== "GET") {
        return errorResponse("method_not_allowed", 405);
      }
      return jsonResponse({ ok: true, service: "persona-sync", version: 1 });
    }

    const match = /^\/v1\/sync\/([^/]+)$/.exec(path);
    if (!match) {
      return errorResponse("not_found", 404);
    }

    let syncId;
    try {
      syncId = decodeURIComponent(match[1]);
    } catch {
      return errorResponse("invalid_sync_id", 400);
    }
    if (!SYNC_ID_RE.test(syncId)) {
      return errorResponse("invalid_sync_id", 400);
    }

    if (!env || !env.DB) {
      return errorResponse("db_not_bound", 500);
    }

    const token = extractToken(request);
    if (!token) {
      return errorResponse("unauthorized", 401);
    }

    try {
      switch (request.method) {
        case "PUT":
          return await handlePut(request, env, syncId, token);
        case "GET":
          return await handleGet(env, syncId, token,
            url.searchParams.get("meta") === "1");
        case "DELETE":
          return await handleDelete(env, syncId, token);
        default:
          return errorResponse("method_not_allowed", 405);
      }
    } catch (err) {
      console.error("persona-sync error:", err && err.message);
      return errorResponse("internal_error", 500);
    }
  },
};
