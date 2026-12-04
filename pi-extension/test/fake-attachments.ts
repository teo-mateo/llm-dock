export const MAX_FETCH_IDS = 8;

export type FakeAttachment = {
  id: string;
  mimeType: string;
  data: string;
};

export type FakeAttachmentStore = Map<string, FakeAttachment>;

export function seedAttachment(store: FakeAttachmentStore, attachment: FakeAttachment): void {
  store.set(attachment.id, attachment);
}

export function isAttachmentFetchIds(value: unknown): value is string[] {
  return (
    Array.isArray(value)
    && value.length > 0
    && value.length <= MAX_FETCH_IDS
    && value.every((id) => typeof id === "string" && id.length > 0)
  );
}

export function handleAttachmentsFetch(
  frame: Record<string, unknown>,
  store: FakeAttachmentStore,
): { status: number; payload: unknown } {
  const ids = frame.ids as string[];
  const attachments: { id: string; mime_type: string; data: string }[] = [];
  for (const id of ids) {
    const entry = store.get(id);
    if (!entry) {
      return { status: 400, payload: { ok: false, protocol: 1, error: "unknown_attachment" } };
    }
    attachments.push({ id: entry.id, mime_type: entry.mimeType, data: entry.data });
  }
  return { status: 200, payload: { ok: true, protocol: 1, attachments } };
}