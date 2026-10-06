import * as v from 'valibot';
import { HttpError } from '../platform/types';
import { schemas } from '../schemas';
import type { Kind } from '../schemas/types';

// biome-ignore lint/suspicious/noExplicitAny: Field types vary by the runtime-validated content/tool schema.
type Data = Record<string, any>;
export function parseContent(kind: Kind, raw: unknown): Data {
    const data = v.parse(schemas[`content.${kind}`]!, raw) as Data;
    if (kind === 'question') {
        const ids = data.options.map((o: Data) => o.id);
        if (new Set(ids).size !== ids.length || (!ids.length && !data.allow_text))
            throw new HttpError(400, 'invalid_question');
        const answer = data.answer;
        if ((data.status === 'answered') !== (answer !== null))
            throw new HttpError(400, 'invalid_answer');
        if (answer !== null) {
            const selected = answer.selected_option_ids;
            if (
                new Set(selected).size !== selected.length ||
                !selected.every((id: string) => ids.includes(id)) ||
                (data.selection_mode === 'single' && selected.length > 1) ||
                (!data.allow_text && answer.text) ||
                (!selected.length && !answer.text) ||
                (data.target_device_id !== null && answer.device_id !== data.target_device_id) ||
                (data.expires_at !== null && answer.answered_at >= data.expires_at)
            )
                throw new HttpError(400, 'invalid_answer');
        }
    }
    if (data.purged_at !== undefined) {
        if (!['task', 'notification'].includes(kind)) throw new HttpError(400, 'invalid_retention');
        const now = data.purged_at;
        const common = { created_at: 0, updated_at: now, deleted_at: now, purged_at: now };
        const expected =
            kind === 'task'
                ? {
                      ...common,
                      title: '削除済み',
                      notes: '',
                      url: null,
                      priority: 0,
                      due_at: null,
                      completed_at: now,
                  }
                : {
                      ...common,
                      source_device_id: '00000000-0000-0000-0000-000000000000',
                      source_key: '',
                      package_name: 'deleted',
                      app_name: '',
                      title: '',
                      body: '',
                      posted_at: 0,
                      dismissed_at: null,
                  };
        if (
            Object.keys(data).length !== Object.keys(expected).length ||
            Object.entries(expected).some(([key, value]) => data[key] !== value)
        )
            throw new HttpError(400, 'invalid_retention');
    }
    return data;
}
