import { z } from 'zod';

export const id = z.uuid();
const text = z.string().max(16000);
const required = text.trim().min(1);
const time = z.number().int().nonnegative();
export const taskUrl = z.string().max(2048).refine(value => {
  if (!/^https?:\/\/(?:\[[0-9a-f:.]+\]|[a-z0-9.-]+)(?::[0-9]{1,5})?(?:[/?#]|$)/i.test(value) || /[\s\\\x00-\x1f\x7f]/u.test(value) || /%(?![0-9a-f]{2})/i.test(value)) return false;
  try { const url = new URL(value); return !!url.hostname && !url.username && !url.password; }
  catch { return false; }
}, 'Use an HTTP or HTTPS URL without credentials or whitespace.').nullable();
const common = { created_at: time, updated_at: time, deleted_at: time.nullable().default(null) };
export const option = z.object({ id: z.string().min(1).max(128), label: z.string().min(1).max(256) });
export const schemas = {
  notification: z.object({ ...common, source_device_id: id, source_key: z.string().max(2048), package_name: required, app_name: z.string().max(256).default(''), title: text, body: text, posted_at: time, dismissed_at: time.nullable().default(null) }),
  task: z.object({ ...common, title: required, notes: text.default(''), url: taskUrl.default(null), priority: z.number().int().min(0).max(9).default(0), due_at: time.nullable().default(null), completed_at: time.nullable().default(null) }),
  memo: z.object({ ...common, body: required }),
  alarm: z.object({ ...common, device_id: id, label: text, trigger_at: time, repeat_rule: z.enum(['once','daily','weekly']).default('once'), enabled: z.boolean().default(true), priority: z.number().int().min(0).max(3).default(2), alert_mode: z.enum(['auto','notification','vibration','alarm']).default('auto') }),
  location: z.object({ ...common, device_id: id, latitude: z.number().min(-90).max(90), longitude: z.number().min(-180).max(180), accuracy_m: z.number().nonnegative(), captured_at: time }),
  question: z.object({ ...common, prompt: required, options: z.array(option).max(8).default([]), selection_mode: z.enum(['single','multiple']).default('single'), allow_text: z.boolean().default(false), target_device_id: id.nullable().default(null), status: z.enum(['pending','answered','cancelled','expired']), expires_at: time.nullable().default(null), answer: z.object({ selected_option_ids: z.array(z.string()), text: text.nullable(), device_id: id, answered_at: time }).nullable().default(null) }),
  report: z.object({ ...common, title: required, summary: text.default(''), body_markdown: required, severity: z.enum(['high','normal','low']).default('normal'), severity_counts: z.object({high:z.number().int().nonnegative(),normal:z.number().int().nonnegative(),low:z.number().int().nonnegative()}).optional(), period_start: time.nullable().default(null), period_end: time.nullable().default(null), report_date: z.iso.date() }),
  device: z.object({ ...common, name: z.string().min(1).max(120) }),
};
export const kinds = z.enum(['notification','task','memo','alarm','location','question','report','device']);
export type Kind = z.infer<typeof kinds>;
export type Content = Record<string, unknown>;
export type RecordValue = { kind: Kind; id: string; version: number; data: Content };
export function parseContent(kind: Kind, value: unknown): Content { return schemas[kind].parse(value); }
export function timestamps() { const now = Date.now(); return { created_at: now, updated_at: now, deleted_at: null }; }
