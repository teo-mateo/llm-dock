import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

import { PATHS } from "../src/protocol.ts";
import { type FakeAttachmentStore, seedAttachment } from "./fake-attachments.ts";
import { handleFrame, type Frame, type Registry } from "./fake-server.ts";

type ContractCase = {
  path: string;
  now: number;
  request: Record<string, unknown>;
  seed_attachments?: { id: string; mime_type: string; data: string }[];
  status: number;
  response: unknown;
};

const cases = JSON.parse(
  readFileSync(new URL("./contract/attachments.json", import.meta.url), "utf8"),
) as ContractCase[];

test("golden attachment fixtures run through the fake", () => {
  const registry: Registry = new Map();
  const attachments: FakeAttachmentStore = new Map();
  registry.set("s1|i1", {
    sessionId: "s1",
    instanceId: "i1",
    lastSeen: cases[0].now,
  });
  for (const [index, entry] of cases.entries()) {
    assert.equal(entry.path, PATHS.attachments);
    for (const seed of entry.seed_attachments ?? []) {
      seedAttachment(attachments, {
        id: seed.id,
        mimeType: seed.mime_type,
        data: seed.data,
      });
    }
    const result = handleFrame(
      entry.path,
      entry.request as Frame,
      registry,
      entry.now,
      new Map(),
      attachments,
    );
    assert.equal(result.status, entry.status, `case ${index} ${entry.path} at ${entry.now}`);
    assert.deepEqual(result.payload, entry.response, `case ${index} ${entry.path} at ${entry.now}`);
  }
});