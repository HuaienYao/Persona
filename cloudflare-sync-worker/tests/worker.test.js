// 本地模拟测试：内存 mock D1 + 直接调用 Worker fetch handler。
// 运行：node --test "tests/*.test.js"   （或 npm test）——无需联网、无需安装 wrangler。
import { test } from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import worker from "../src/index.js";

// ---------- 内存 mock D1（prepare/bind/first/all/run/batch 最小子集）----------
class MockStatement {
  constructor(db, sql) {
    this.db = db;
    this.sql = sql.replace(/\s+/g, " ").trim();
    this.args = [];
  }
  bind(...args) {
    this.args = args;
    return this;
  }
  execute() {
    const { records, chunks } = this.db;
    const sql = this.sql;
    if (sql.startsWith("SELECT sync_id, auth_hash")) {
      const row = records.get(this.args[0]);
      return row ? { ...row } : null;
    }
    if (sql.startsWith("SELECT data FROM sync_chunks")) {
      const byIdx = chunks.get(this.args[0]) || new Map();
      return [...byIdx.entries()]
        .sort((a, b) => a[0] - b[0])
        .map(([, data]) => ({ data }));
    }
    if (sql.startsWith("DELETE FROM sync_chunks")) {
      chunks.delete(this.args[0]);
      return { success: true };
    }
    if (sql.startsWith("DELETE FROM sync_records")) {
      records.delete(this.args[0]);
      return { success: true };
    }
    if (sql.startsWith("INSERT INTO sync_records")) {
      const [sync_id, auth_hash, updated_at, device, chunk_count, created_at] =
        this.args;
      const prev = records.get(sync_id);
      records.set(sync_id, {
        sync_id,
        auth_hash,
        updated_at,
        device,
        chunk_count,
        // ON CONFLICT DO UPDATE 不改 created_at
        created_at: prev ? prev.created_at : created_at,
      });
      return { success: true };
    }
    if (sql.startsWith("INSERT INTO sync_chunks")) {
      const [sync_id, idx, data] = this.args;
      if (!chunks.has(sync_id)) chunks.set(sync_id, new Map());
      chunks.get(sync_id).set(idx, data);
      return { success: true };
    }
    throw new Error(`mock D1 不认识的 SQL: ${sql}`);
  }
  async first() {
    const result = this.execute();
    return result ?? null;
  }
  async all() {
    const result = this.execute();
    return { results: Array.isArray(result) ? result : [], success: true };
  }
  async run() {
    this.execute();
    return { success: true };
  }
}

class MockD1 {
  constructor() {
    this.records = new Map(); // sync_id -> row
    this.chunks = new Map(); // sync_id -> Map(idx -> data)
  }
  prepare(sql) {
    return new MockStatement(this, sql);
  }
  async batch(statements) {
    // 模拟 D1 batch 的事务性：失败回滚到执行前状态。
    const recordsSnapshot = structuredClone(this.records);
    const chunksSnapshot = structuredClone(this.chunks);
    try {
      const out = [];
      for (const stmt of statements) out.push(stmt.execute());
      return out;
    } catch (err) {
      this.records = recordsSnapshot;
      this.chunks = chunksSnapshot;
      throw err;
    }
  }
}

// ---------- 辅助 ----------
const TOKEN = "a".repeat(64);
const WRONG_TOKEN = "b".repeat(64);
const SYNC_ID = "my-sync_id-01";

function makeEnv(extra = {}) {
  return { DB: new MockD1(), ...extra };
}

async function call(env, method, path, { token, body, headers = {} } = {}) {
  const init = { method, headers: { ...headers } };
  if (token !== undefined) init.headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) {
    init.headers["Content-Type"] = "application/json";
    init.body = typeof body === "string" ? body : JSON.stringify(body);
  }
  const res = await worker.fetch(
    new Request(`https://persona-sync.example.workers.dev${path}`, init),
    env,
  );
  const text = await res.text();
  let json = null;
  try {
    json = JSON.parse(text);
  } catch {
    /* 204 等无 body */
  }
  return { status: res.status, json, headers: res.headers };
}

function putBody(blob, updatedAt = 1735689600000, device = "android") {
  return { blob, updatedAt, device };
}

// ---------- 测试 ----------
test("健康检查 GET /", async () => {
  const env = makeEnv();
  const { status, json, headers } = await call(env, "GET", "/");
  assert.equal(status, 200);
  assert.deepEqual(json, { ok: true, service: "persona-sync", version: 1 });
  assert.equal(headers.get("Access-Control-Allow-Origin"), "*");
});

test("CORS 预检 OPTIONS", async () => {
  const env = makeEnv();
  const { status, headers } = await call(env, "OPTIONS", `/v1/sync/${SYNC_ID}`);
  assert.equal(status, 204);
  assert.equal(headers.get("Access-Control-Allow-Origin"), "*");
  assert.match(headers.get("Access-Control-Allow-Methods"), /PUT/);
  assert.match(headers.get("Access-Control-Allow-Headers"), /Authorization/);
});

test("首次 PUT 创建 + GET 往返，服务端只存 token 哈希", async () => {
  const env = makeEnv();
  const blob = Buffer.from("ciphertext-密文").toString("base64");

  const put = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody(blob),
  });
  assert.equal(put.status, 200);
  assert.deepEqual(put.json, { ok: true, updatedAt: 1735689600000 });

  const get = await call(env, "GET", `/v1/sync/${SYNC_ID}`, { token: TOKEN });
  assert.equal(get.status, 200);
  assert.deepEqual(get.json, {
    blob,
    updatedAt: 1735689600000,
    device: "android",
  });

  // 零知识：库里存的是 hex(SHA-256(token))，不是 token 本身
  const row = env.DB.records.get(SYNC_ID);
  const expectedHash = createHash("sha256").update(TOKEN).digest("hex");
  assert.equal(row.auth_hash, expectedHash);
  assert.notEqual(row.auth_hash, TOKEN);
  assert.equal(row.chunk_count, 1);
});

test("错 token：GET / PUT / DELETE 均 401", async () => {
  const env = makeEnv();
  await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("QUJD"),
  });

  const get = await call(env, "GET", `/v1/sync/${SYNC_ID}`, {
    token: WRONG_TOKEN,
  });
  assert.equal(get.status, 401);

  const put = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: WRONG_TOKEN,
    body: putBody("REVG"),
  });
  assert.equal(put.status, 401);

  const del = await call(env, "DELETE", `/v1/sync/${SYNC_ID}`, {
    token: WRONG_TOKEN,
  });
  assert.equal(del.status, 401);

  // 记录未被错 token 的请求改动或删除
  const after = await call(env, "GET", `/v1/sync/${SYNC_ID}`, { token: TOKEN });
  assert.equal(after.status, 200);
  assert.equal(after.json.blob, "QUJD");
});

test("不存在的 syncId：GET / DELETE 返回 404 not_found", async () => {
  const env = makeEnv();
  const get = await call(env, "GET", "/v1/sync/never-existed", {
    token: TOKEN,
  });
  assert.equal(get.status, 404);
  assert.deepEqual(get.json, { error: "not_found" });

  const del = await call(env, "DELETE", "/v1/sync/never-existed", {
    token: TOKEN,
  });
  assert.equal(del.status, 404);
});

test("DELETE 后 GET 返回 404，分片一并清除", async () => {
  const env = makeEnv();
  await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("QUJD"),
  });

  const del = await call(env, "DELETE", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
  });
  assert.equal(del.status, 200);
  assert.deepEqual(del.json, { ok: true });
  assert.equal(env.DB.records.has(SYNC_ID), false);
  assert.equal(env.DB.chunks.has(SYNC_ID), false);

  const get = await call(env, "GET", `/v1/sync/${SYNC_ID}`, { token: TOKEN });
  assert.equal(get.status, 404);
});

test("syncId 不合规返回 400", async () => {
  const env = makeEnv();
  for (const bad of ["short", "has.dot.in.it", "has space in", "x".repeat(65)]) {
    const { status } = await call(
      env,
      "GET",
      `/v1/sync/${encodeURIComponent(bad)}`,
      { token: TOKEN },
    );
    assert.equal(status, 400, `syncId=${bad} 应为 400`);
  }
});

test("缺失或过短 token 返回 401", async () => {
  const env = makeEnv();
  const noToken = await call(env, "GET", `/v1/sync/${SYNC_ID}`);
  assert.equal(noToken.status, 401);

  const shortToken = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: "too-short",
    body: putBody("QUJD"),
  });
  assert.equal(shortToken.status, 401);
});

test("大 blob（>2MB）分片存储并完整往返", async () => {
  const env = makeEnv();
  // 2.5MB 确定性伪 base64 内容
  const unit = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  const blob = unit.repeat(Math.ceil((2.5 * 1024 * 1024) / unit.length));
  assert.ok(blob.length > 2 * 1024 * 1024);

  const put = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody(blob),
  });
  assert.equal(put.status, 200);

  const row = env.DB.records.get(SYNC_ID);
  assert.ok(row.chunk_count >= 3, `应分多片，实际 ${row.chunk_count}`);
  for (const data of env.DB.chunks.get(SYNC_ID).values()) {
    assert.ok(data.length <= 900_000, `单片 ${data.length} 超过 900KB`);
  }

  const get = await call(env, "GET", `/v1/sync/${SYNC_ID}`, { token: TOKEN });
  assert.equal(get.status, 200);
  assert.equal(get.json.blob, blob);
});

test("覆盖更新：新 blob / updatedAt / device 生效，旧分片不残留", async () => {
  const env = makeEnv();
  const bigBlob = "Q".repeat(2_000_000); // 3 片
  await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody(bigBlob, 1000, "android"),
  });
  assert.equal(env.DB.records.get(SYNC_ID).chunk_count, 3);

  const put = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("c21hbGw=", 2000, "desktop"),
  });
  assert.equal(put.status, 200);
  assert.deepEqual(put.json, { ok: true, updatedAt: 2000 });

  const get = await call(env, "GET", `/v1/sync/${SYNC_ID}`, { token: TOKEN });
  assert.deepEqual(get.json, {
    blob: "c21hbGw=",
    updatedAt: 2000,
    device: "desktop",
  });
  assert.equal(env.DB.chunks.get(SYNC_ID).size, 1);
});

test("blob 超过 16MB 返回 413", async () => {
  const env = makeEnv();
  const blob = "Q".repeat(16 * 1024 * 1024 + 1);
  const put = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody(blob),
  });
  assert.equal(put.status, 413);
  assert.equal(env.DB.records.has(SYNC_ID), false);
});

test("非法 body 返回 400", async () => {
  const env = makeEnv();
  const notJson = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: "this is not json",
  });
  assert.equal(notJson.status, 400);

  const noBlob = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: { updatedAt: 1000, device: "android" },
  });
  assert.equal(noBlob.status, 400);

  const badDevice = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("QUJD", 1000, "iphone"),
  });
  assert.equal(badDevice.status, 400);
});

test("SETUP_SECRET 设置时：首次创建需匹配的头，后续更新不需要", async () => {
  const env = makeEnv({ SETUP_SECRET: "s3cret-setup-value" });

  const noHeader = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("QUJD"),
  });
  assert.equal(noHeader.status, 403);

  const wrongHeader = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("QUJD"),
    headers: { "X-Setup-Secret": "wrong" },
  });
  assert.equal(wrongHeader.status, 403);

  const created = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("QUJD"),
    headers: { "X-Setup-Secret": "s3cret-setup-value" },
  });
  assert.equal(created.status, 200);

  // 记录已存在后，普通 PUT（App 不带该头）正常工作
  const updated = await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("REVG", 3000),
  });
  assert.equal(updated.status, 200);
});

test("未知路径 404，不支持的方法 405", async () => {
  const env = makeEnv();
  const unknown = await call(env, "GET", "/v1/nope", { token: TOKEN });
  assert.equal(unknown.status, 404);

  const post = await call(env, "POST", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("QUJD"),
  });
  assert.equal(post.status, 405);
});

test("GET ?meta=1 只返回更新时间/设备，不带 blob", async () => {
  const env = makeEnv();
  await call(env, "PUT", `/v1/sync/${SYNC_ID}`, {
    token: TOKEN,
    body: putBody("QUJD", 223456, "desktop"),
  });
  const meta = await call(env, "GET", `/v1/sync/${SYNC_ID}?meta=1`, {
    token: TOKEN,
  });
  assert.equal(meta.status, 200);
  assert.deepEqual(meta.json, {
    exists: true, updatedAt: 223456, device: "desktop",
  });
  const missing = await call(env, "GET", "/v1/sync/nope-sync-id?meta=1", {
    token: TOKEN,
  });
  assert.equal(missing.status, 404);
});
