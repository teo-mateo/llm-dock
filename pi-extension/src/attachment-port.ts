import {
  buildAttachmentsFetch,
  classifyResponse,
  parseResponse,
  PATHS,
  type AttachmentRecord,
} from "./protocol.ts";
import { postJson, type RequestFn } from "./transport.ts";

export const ATTACHMENT_FETCH_TIMEOUT_MS = 60_000;

export type FetchedAttachment = {
  type: "image";
  data: string;
  mimeType: string;
};

export type AttachmentFetchResult =
  | { ok: true; attachments: FetchedAttachment[] }
  | { ok: false };

export type AttachmentPort = {
  fetch(ids: string[]): Promise<AttachmentFetchResult>;
};

export type DashboardAttachmentPortOptions = {
  socketPath: string;
  sessionId: () => string | undefined;
  instanceId: () => string | undefined;
  request?: RequestFn;
  timeoutMs?: number;
};

function isAttachmentRecord(value: unknown): value is AttachmentRecord {
  if (!value || typeof value !== "object") return false;
  const record = value as AttachmentRecord;
  return (
    typeof record.id === "string"
    && typeof record.mime_type === "string"
    && typeof record.data === "string"
  );
}

export function createDashboardAttachmentPort(
  options: DashboardAttachmentPortOptions,
): AttachmentPort {
  const request = options.request ?? postJson;
  const timeoutMs = options.timeoutMs ?? ATTACHMENT_FETCH_TIMEOUT_MS;
  return {
    async fetch(ids: string[]): Promise<AttachmentFetchResult> {
      const sessionId = options.sessionId();
      const instanceId = options.instanceId();
      if (!sessionId || !instanceId) return { ok: false };
      let response;
      try {
        response = await request(
          options.socketPath,
          PATHS.attachments,
          buildAttachmentsFetch({
            session_id: sessionId,
            instance_id: instanceId,
            ids,
          }),
          timeoutMs,
        );
      } catch {
        return { ok: false };
      }
      if (classifyResponse(response.status, response.body) !== "ok") return { ok: false };
      const records = parseResponse(response.body)?.attachments;
      if (!Array.isArray(records) || records.length !== ids.length) return { ok: false };
      const attachments: FetchedAttachment[] = [];
      for (const [index, record] of records.entries()) {
        if (!isAttachmentRecord(record) || record.id !== ids[index]) return { ok: false };
        attachments.push({ type: "image", data: record.data, mimeType: record.mime_type });
      }
      return { ok: true, attachments };
    },
  };
}