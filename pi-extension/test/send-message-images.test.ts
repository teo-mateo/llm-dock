import { test } from "node:test";
import assert from "node:assert/strict";

import type { AttachmentPort, FetchedAttachment } from "../src/attachment-port.ts";
import { Delivery } from "../src/delivery.ts";
import { createSendMessageImagesHandler } from "../src/send-message-images.ts";

const IMAGE: FetchedAttachment = { type: "image", data: "aGVsbG8=", mimeType: "image/png" };
const IMAGE2: FetchedAttachment = { type: "image", data: "d29ybGQ=", mimeType: "image/jpeg" };

function makePort(idle: boolean) {
  const sends: Array<{ content: unknown; mode: "turn" | "steer" }> = [];
  const notices: string[] = [];
  return {
    port: {
      isIdle: () => idle,
      send: (content: unknown, mode: "turn" | "steer") => { sends.push({ content, mode }); },
      notify: (text: string) => { notices.push(text); },
    },
    sends,
    notices,
  };
}

function fixedPort(attachments: FetchedAttachment[], fail = false): AttachmentPort & { fetched: string[][] } {
  const fetched: string[][] = [];
  return {
    fetched,
    fetch: async (ids: string[]) => {
      fetched.push([...ids]);
      if (fail) return { ok: false };
      return { ok: true, attachments };
    },
  };
}

test("image-only send builds parts without a text part", async () => {
  const { port, sends } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE]), () => 100);
  const result = await handler({ text: "", attachments: ["a1"] });
  assert.deepEqual(result, { command_id: "send-images-1", ok: true, error: null });
  assert.deepEqual(sends, [{ content: [IMAGE], mode: "turn" }]);
  assert.equal(delivery.pending(), 0);
});

test("text plus images puts the text part first", async () => {
  const { port, sends } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE, IMAGE2]), () => 100);
  await handler({ text: "look", attachments: ["a1", "a2"] });
  assert.deepEqual(sends, [{
    content: [{ type: "text", text: "look" }, IMAGE, IMAGE2],
    mode: "turn",
  }]);
});

test("blank-without-images is invalid_args", async () => {
  const { port, sends } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE]), () => 100);
  const result = await handler({ text: "", attachments: [] });
  assert.deepEqual(result, { command_id: "send-images-invalid", ok: false, error: "invalid_args" });
  assert.equal(sends.length, 0);
});

test("missing attachments is invalid_args", async () => {
  const { port, sends } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE]), () => 100);
  const result = await handler({ text: "look" });
  assert.deepEqual(result, { command_id: "send-images-invalid", ok: false, error: "invalid_args" });
  assert.equal(sends.length, 0);
});

test("more than 8 ids is invalid_args", async () => {
  const { port, sends } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE]), () => 100);
  const ids = Array.from({ length: 9 }, (_, index) => `a${index}`);
  const result = await handler({ text: "look", attachments: ids });
  assert.deepEqual(result, { command_id: "send-images-invalid", ok: false, error: "invalid_args" });
  assert.equal(sends.length, 0);
});

test("non-string or empty ids are invalid_args", async () => {
  const { port, sends } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE]), () => 100);
  assert.equal((await handler({ text: "look", attachments: ["a1", ""] })).error, "invalid_args");
  assert.equal((await handler({ text: "look", attachments: ["a1", 42] })).error, "invalid_args");
  assert.equal((await handler({ text: "look", attachments: "a1" })).error, "invalid_args");
  assert.equal(sends.length, 0);
});

test("over-long text is invalid_args", async () => {
  const { port, sends } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE]), () => 100);
  const result = await handler({ text: "x".repeat(32001), attachments: ["a1"] });
  assert.deepEqual(result, { command_id: "send-images-invalid", ok: false, error: "invalid_args" });
  assert.equal(sends.length, 0);
});

test("fetch failure is attachment_fetch_failed and never sends", async () => {
  const { port, sends, notices } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE], true), () => 100);
  const result = await handler({ text: "look", attachments: ["a1"] });
  assert.deepEqual(result, { command_id: "send-images-failed", ok: false, error: "attachment_fetch_failed" });
  assert.equal(sends.length, 0);
  assert.equal(notices.length, 0);
  assert.equal(delivery.pending(), 0);
});

test("fetch failure carries the supplied command id", async () => {
  const { port } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE], true), () => 100);
  const result = await handler({ text: "look", attachments: ["a1"] }, "remote-8");
  assert.deepEqual(result, { command_id: "remote-8", ok: false, error: "attachment_fetch_failed" });
});

test("fetch receives exactly the requested ids", async () => {
  const { port } = makePort(true);
  const delivery = new Delivery();
  const attachments = fixedPort([IMAGE, IMAGE2]);
  const handler = createSendMessageImagesHandler(port, delivery, attachments, () => 100);
  await handler({ text: "look", attachments: ["a2", "a1"] });
  assert.deepEqual(attachments.fetched, [["a2", "a1"]]);
});

test("busy steers and tracks imageCount and ids", async () => {
  const { port, sends } = makePort(false);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE, IMAGE2]), () => 100);
  const result = await handler({ text: "look", attachments: ["a1", "a2"] }, "remote-1");
  assert.equal(result.ok, true);
  assert.deepEqual(sends, [{
    content: [{ type: "text", text: "look" }, IMAGE, IMAGE2],
    mode: "steer",
  }]);
  assert.equal(delivery.pending(), 1);
  const [entry] = delivery.settle();
  assert.equal(entry.commandId, "remote-1");
  assert.equal(entry.text, "look");
  assert.deepEqual(entry.attachmentIds, ["a1", "a2"]);
  assert.equal(delivery.observe("look", 2), "remote-1");
  assert.equal(delivery.observe("look", 0), null);
});

test("busy whitespace-only text still matches the empty mirror text", async () => {
  const { port, sends } = makePort(false);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE]), () => 100);
  await handler({ text: "   ", attachments: ["a1"] }, "remote-2");
  assert.deepEqual(sends[0].content, [IMAGE]);
  assert.equal(delivery.observe("", 1), "remote-2");
});

test("notify line shows the image count", async () => {
  const { port, notices } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE, IMAGE2]), () => 100);
  await handler({ text: "a".repeat(100), attachments: ["a1", "a2"] });
  assert.deepEqual(notices, [`📱 [2 images] ${"a".repeat(80)}`]);
});

test("image-only notify keeps the empty text", async () => {
  const { port, notices } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE]), () => 100);
  await handler({ attachments: ["a1"] });
  assert.deepEqual(notices, ["📱 [1 images] "]);
});

test("idle send passes parts with mode turn and no tracking", async () => {
  const { port, sends } = makePort(true);
  const delivery = new Delivery();
  const handler = createSendMessageImagesHandler(port, delivery, fixedPort([IMAGE]), () => 100);
  await handler({ text: "look", attachments: ["a1"] });
  assert.deepEqual(sends, [{ content: [{ type: "text", text: "look" }, IMAGE], mode: "turn" }]);
  assert.equal(delivery.pending(), 0);
});