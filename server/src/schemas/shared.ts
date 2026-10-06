import { base64urlnopad } from '@scure/base';
import * as v from 'valibot';
export const str = (maxLength = 16000, minLength = 0) =>
    v.pipe(v.string(), v.maxLength(maxLength), v.minLength(minLength));
export const int = (minimum = 0, maximum = Number.MAX_SAFE_INTEGER) =>
    v.pipe(
        v.number(),
        v.integer(),
        v.minValue(minimum),
        v.maxValue(maximum),
        v.metadata({ format: 'int64' }),
    );
export const enumeration = <const T extends readonly string[]>(values: T) => v.picklist(values);
export const optional = v.optional;
export const nullable = v.nullable;
export const def = v.optional;
export function object<T extends v.ObjectEntries>(entries: T, strip = false) {
    const properties: T = Object.assign(Object.create(null), entries);
    return v.pipe(
        strip ? v.object(properties) : v.strictObject(properties),
        v.metadata({ 'x-strip': strip }),
    );
}
export const required = v.pipe(
    v.string(),
    v.maxLength(16000),
    v.trim(),
    v.minLength(1),
    v.metadata({ 'x-trim': true }),
);
export const bool = (value = false) => v.optional(v.boolean(), value);
export const kinds = [
    'notification',
    'task',
    'memo',
    'alarm',
    'location',
    'question',
    'report',
    'device',
] as const;
export const kind = enumeration(kinds);
export const uuid = v.pipe(
    v.string(),
    v.regex(
        /^(?:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89aAbB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}|00000000-0000-0000-0000-000000000000|[fF]{8}-[fF]{4}-[fF]{4}-[fF]{4}-[fF]{12})$/,
    ),
);
export const token = v.pipe(v.string(), v.regex(/^[A-Za-z0-9_-]{43}$/));
export const canonical = (min: number, max: number) =>
    v.pipe(
        str(Math.ceil((max * 4) / 3), 1),
        v.regex(/^[A-Za-z0-9_-]+$/),
        v.check((value) => {
            try {
                const raw = base64urlnopad.decode(value);
                return raw.length >= min && raw.length <= max;
            } catch {
                return false;
            }
        }),
        v.metadata({ 'x-base64': [min, max] }),
    );
// Reject credentials and ambiguous syntax before URL normalization.
// biome-ignore lint/suspicious/noControlCharactersInRegex: URL controls must be rejected before URL normalization.
const unsafeUrlCharacters = /[\s\\\x00-\x1f\x7f]/u;
export const url = v.nullable(
    v.pipe(
        str(2048),
        v.check((value) => {
            if (
                !/^https?:\/\/(?:\[[0-9a-f:.]+\]|[a-z0-9.-]+)(?::[0-9]{1,5})?(?:[/?#]|$)/i.test(
                    value,
                ) ||
                unsafeUrlCharacters.test(value) ||
                /%(?![0-9a-f]{2})/i.test(value)
            )
                return false;
            try {
                const parsed = new URL(value);
                return !!parsed.hostname && !parsed.username && !parsed.password;
            } catch {
                return false;
            }
        }),
        v.metadata({ 'x-url': true }),
    ),
);
export const date = v.pipe(
    v.string(),
    v.regex(/^\d{4}-\d{2}-\d{2}$/),
    v.check((value) => {
        const date = new Date(value);
        return Number.isFinite(date.getTime()) && date.toISOString().slice(0, 10) === value;
    }),
    v.metadata({ 'x-date': true }),
);
export const common = {
    created_at: int(),
    updated_at: int(),
    deleted_at: def(nullable(int()), null),
};
export const option = object({ id: str(128, 1), label: str(256, 1) }, true);
export const options = def(v.pipe(v.array(option), v.maxLength(8)), () => []);
export const mode = enumeration(['single', 'multiple']);
export const status = enumeration(['pending', 'answered', 'cancelled', 'expired']);
export const severity = enumeration(['high', 'normal', 'low']);
export const counts = object({ high: int(), normal: int(), low: int() }, true);
export const repeat = enumeration(['once', 'daily', 'weekly']);
export const alert = enumeration(['auto', 'notification', 'vibration', 'alarm']);
export const timeNull = () => def(nullable(int()), null);
export const fields = {
    title: required,
    notes: def(str(), ''),
    url: def(url, null),
    priority: def(int(0, 9), 0),
    due_at: timeNull(),
};
export const alarmFields = {
    label: def(str(), ''),
    trigger_at: int(1),
    repeat_rule: def(repeat, 'once'),
    enabled: bool(true),
    priority: def(int(0, 3), 2),
    alert_mode: def(alert, 'auto'),
};
// PATCH fields must never acquire CREATE defaults.
export const patch = <T extends v.ObjectEntries>(values: T) =>
    Object.fromEntries(
        Object.entries(values).map(([name, schema]) => [
            name,
            v.optional(
                schema.type === 'optional'
                    ? v.unwrap(schema as v.OptionalSchema<v.GenericSchema, undefined>)
                    : schema,
            ),
        ]),
    );
export const limit = def(int(1, 200), 50);
export const idInput = { id: uuid };
export const scope = enumeration(['anmm:read', 'anmm:write', 'fcm:send']);
export const uniqueItems = v.checkItems<string[]>(
    (item, index, array) => array.indexOf(item) === index,
);
