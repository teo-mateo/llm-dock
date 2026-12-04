import { test } from "node:test";
import assert from "node:assert/strict";

import { ATTACHMENT_FETCH_TIMEOUT_MS, createDashboardAttachmentPort } from "../src/attachment-port.ts";
import { PATHS, PROTOCOL_VERSION } from "../src/protocol.ts";
import type { TransportResult } from "../src/transport.ts";

type Call = { socketPath: string; path: string; payload: unknown; timeoutMs: number };

function fixedRequest(result: TransportResult) {
  const calls: Call[] = [];
  const request = async (socketPath: string, path: string, payload: unknown, timeoutMs: number): Promise<TransportResult> => {
    calls.push({ socketPath, path, payload, timeoutMs });
    return result;
  };
  return { request, calls };
}

function throwingRequest() {
  const calls: Call[] = [];
  const request = async (socketPath: string, path: string, payload: unknown, timeoutMs: number): Promise<TransportResult> => {
    calls.push({ socketPath, path, payload, timeoutMs });
    throw new Error("socket gone");
  };
  return { request, calls };
}

function okBody(attachments: unknown[]): string {
  return JSON.stringify({ ok: true, protocol: PROTOCOL_VERSION, attachments });
}

const RECORD_1 = { id: "a1", mime_type: "image/png", data: "ZGF0YTE=" };
const RECORD_2 = { id: "a2", mime_type: "image/jpeg", data: "ZGF0YTI=" };

test("happy path maps records to image parts and sends the fetch frame", async () => {
  const stub = fixedRequest({ status: 200, body: okBody([RECORD_1, RECORD_2]) });
  const port = createDashboardAttachmentPort({
    socketPath: "/tmp/fake.sock",
    sessionId: () => "s1",
    instanceId: () => "i1",
    request: stub.request,
  });
  const result = await port.fetch(["a1", "a2"]);
  assert.deepEqual(result, {
    ok: true,
    attachments: [
      { type: "image", data: "ZGF0YTE=", mimeType: "image/png" },
      { type: "image", data: "ZGF0YTI=", mimeType: "image/jpeg" },
    ],
  });
  assert.deepEqual(stub.calls, [{
    socketPath: "/tmp/fake.sock",
    path: PATHS.attachments,
    payload: {
      protocol: PROTOCOL_VERSION,
      type: "attachments_fetch",
      session_id: "s1",
      instance_id: "i1",
      ids: ["a1", "a2"],
    },
    timeoutMs: ATTACHMENT_FETCH_TIMEOUT_MS,
  }]);
});

test("fewer records than ids fails", async () => {
  const stub = fixedRequest({ status: 200, body: okBody([RECORD_1]) });
  const port = createDashboardAttachmentPort({
    socketPath: "/tmp/fake.sock",
    sessionId: () => "s1",
    instanceId: () => "i1",
    request: stub.request,
  });
  assert.deepEqual(await port.fetch(["a1", "a2"]), { ok: false });
});

test("more records than ids fails", async () => {
  const stub = fixedRequest({ status: 200, body: okBody([RECORD_1, RECORD_2, RECORD_1]) });
  const port = createDashboardAttachmentPort({
    socketPath: "/tmp/fake.sock",
    sessionId: () => "s1",
    instanceId: () => "i1",
    request: stub.request,
  });
  assert.deepEqual(await port.fetch(["a1", "a2"]), { ok: false });
});

test("records in a different order than requested fail", async () => {
  const stub = fixedRequest({ status: 200, body: okBody([RECORD_2, RECORD_1]) });
  const port = createDashboardAttachmentPort({
    socketPath: "/tmp/fake.sock",
    sessionId: () => "s1",
    instanceId: () => "i1",
    request: stub.request,
  });
  assert.deepEqual(await port.fetch(["a1", "a2"]), { ok: false });
});

test("a record missing data fails", async () => {
  const stub = fixedRequest({ status: 200, body: okBody([{ id: "a1", mime_type: "image/png" }]) });
  const port = createDashboardAttachmentPort({
    socketPath: "/tmp/fake.sock",
    sessionId: () => "s1",
    instanceId: () => "i1",
    request: stub.request,
  });
  assert.deepEqual(await port.fetch(["a1"]), { ok: false });
});

test("a not-ok body fails even when the attachments are well-formed", async () => {
  const body = JSON.stringify({ ok: false, protocol: PROTOCOL_VERSION, error: "rejected", attachments: [RECORD_1] });
  const stub = fixedRequest({ status: 200, body });
  const port = createDashboardAttachmentPort({
    socketPath: "/tmp/fake.sock",
    sessionId: () => "s1",
    instanceId: () => "i1",
    request: stub.request,
  });
  assert.deepEqual(await port.fetch(["a1"]), { ok: false });
});

test("a throwing request fails", async () => {
  const stub = throwingRequest();
  const port = createDashboardAttachmentPort({
    socketPath: "/tmp/fake.sock",
    sessionId: () => "s1",
    instanceId: () => "i1",
    request: stub.request,
  });
  assert.deepEqual(await port.fetch(["a1"]), { ok: false });
  assert.equal(stub.calls.length, 1);
});

test("a missing session id sends no request at all", async () => {
  const stub = fixedRequest({ status: 200, body: okBody([RECORD_1]) });
  const port = createDashboardAttachmentPort({
    socketPath: "/tmp/fake.sock",
    sessionId: () => undefined,
    instanceId: () => "i1",
    request: stub.request,
  });
  assert.deepEqual(await port.fetch(["a1"]), { ok: false });
  assert.equal(stub.calls.length, 0);
});

test("a missing instance id sends no request at all", async () => {
  const stub = fixedRequest({ status: 200, body: okBody([RECORD_1]) });
  const port = createDashboardAttachmentPort({
    socketPath: "/tmp/fake.sock",
    sessionId: () => "s1",
    instanceId: () => undefined,
    request: stub.request,
  });
  assert.deepEqual(await port.fetch(["a1"]), { ok: false });
  assert.equal(stub.calls.length, 0);
});