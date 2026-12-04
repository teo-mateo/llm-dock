import type { AttachmentPort, FetchedAttachment } from "./attachment-port.ts";
import { Delivery } from "./delivery.ts";
import type { CommandResult } from "./protocol.ts";
import { MAX_SEND_TEXT, type ContentPart, type SendPort } from "./send-message.ts";

export const MAX_ATTACHMENTS_PER_MESSAGE = 8;

export type SendMessageImagesHandler = (
  args: unknown,
  commandId?: string,
) => Promise<CommandResult>;

export function buildContentParts(text: string, attachments: FetchedAttachment[]): ContentPart[] {
  const parts: ContentPart[] = [];
  if (text.trim().length > 0) parts.push({ type: "text", text });
  for (const attachment of attachments) parts.push(attachment);
  return parts;
}

export function createSendMessageImagesHandler(
  port: SendPort,
  delivery: Delivery,
  attachments: AttachmentPort,
  now: () => number,
): SendMessageImagesHandler {
  let sequence = 0;
  return async (args, commandId) => {
    const body = (args ?? {}) as { text?: unknown; attachments?: unknown };
    const text = typeof body.text === "string" ? body.text : "";
    const ids = body.attachments;
    if (
      !Array.isArray(ids)
      || ids.length === 0
      || ids.length > MAX_ATTACHMENTS_PER_MESSAGE
      || ids.some((id) => typeof id !== "string" || !id)
      || text.length > MAX_SEND_TEXT
    ) {
      return { command_id: "send-images-invalid", ok: false, error: "invalid_args" };
    }
    const fetched = await attachments.fetch(ids);
    if (!fetched.ok) {
      return {
        command_id: commandId ?? "send-images-failed",
        ok: false,
        error: "attachment_fetch_failed",
      };
    }
    sequence += 1;
    const actualId = commandId ?? `send-images-${sequence}`;
    const imageCount = fetched.attachments.length;
    const parts = buildContentParts(text, fetched.attachments);
    port.notify(`📱 [${imageCount} images] ${text.slice(0, 80)}`);
    if (port.isIdle()) {
      port.send(parts, "turn");
    } else {
      port.send(parts, "steer");
      delivery.track(actualId, text, imageCount, now(), [...(ids as string[])]);
    }
    return { command_id: actualId, ok: true, error: null };
  };
}