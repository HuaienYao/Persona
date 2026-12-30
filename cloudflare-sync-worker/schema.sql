-- 千面 Persona 同步 Worker — D1 建表
-- 服务端零知识：只存密文分片与 token 的 SHA-256 哈希，不存明文密码、不存明文数据。

CREATE TABLE IF NOT EXISTS sync_records (
  sync_id     TEXT PRIMARY KEY,
  auth_hash   TEXT NOT NULL,          -- hex(SHA-256(token))
  updated_at  INTEGER,                -- 客户端上报的 epoch 毫秒
  device      TEXT,                   -- android | desktop
  chunk_count INTEGER,                -- blob 分片数
  created_at  INTEGER                 -- 首次创建的 epoch 毫秒
);

CREATE TABLE IF NOT EXISTS sync_chunks (
  sync_id TEXT NOT NULL,
  idx     INTEGER NOT NULL,           -- 分片序号，从 0 开始
  data    TEXT NOT NULL,              -- 密文 blob 的一段，每片 ≤ 900KB 字符
  PRIMARY KEY (sync_id, idx)
);
