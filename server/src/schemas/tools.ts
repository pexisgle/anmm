import type * as v from 'valibot';
import {
    alarmFields,
    bool,
    counts,
    date,
    def,
    fields,
    idInput,
    int,
    limit,
    mode,
    nullable,
    object,
    optional,
    options,
    patch,
    required,
    severity,
    status,
    str,
    uuid,
} from './shared';
export type Tool = {
    name: string;
    description: string;
    write: boolean;
    retryable: boolean;
    schema: string;
    scope: 'anmm:read' | 'anmm:write';
    targetKind?: string;
};
export function registerTools(schemas: Record<string, v.GenericSchema>): Tool[] {
    const tools: Tool[] = [];
    function tool(
        name: string,
        description: string,
        properties: Record<string, v.GenericSchema>,
        write = false,
    ) {
        const retryable = write && !name.startsWith('operations.');
        schemas[`tool.${name}`] = object(properties, true);
        const mcpProperties: v.ObjectEntries = { ...properties };
        if (retryable)
            mcpProperties.request_id = name === 'notifications.send' ? uuid : optional(uuid);
        schemas[`mcp.${name}`] = object(mcpProperties, true);
        const targetKind = (
            {
                notifications: 'notification',
                tasks: 'task',
                memos: 'memo',
                alarms: 'alarm',
                questions: 'question',
                reports: 'report',
            } as Record<string, string>
        )[name.split('.')[0]];
        tools.push({
            name,
            description,
            write,
            retryable,
            schema: `mcp.${name}`,
            scope: write ? 'anmm:write' : 'anmm:read',
            ...(retryable ? { targetKind } : {}),
        });
    }
    tool(
        'operations.get',
        'Get the status of a completed server operation. No decrypted content is returned.',
        {
            operation_id: uuid,
        },
    );
    tool('operations.list', 'List recent completed server operations.', { limit });
    tool('devices.list', 'List registered Android devices.', {});
    tool('locations.get', 'Read the last synchronized approximate device location.', {
        device_id: optional(uuid),
    });
    tool('notifications.list', 'List collected notifications.', {
        limit,
        offset: def(int(), 0),
        include_dismissed: bool(),
        source_device_id: optional(uuid),
    });
    tool('notifications.search', 'Search decrypted notification titles and bodies.', {
        query: required,
        package_name: optional(required),
        limit,
        include_dismissed: bool(),
        source_device_id: optional(uuid),
    });
    tool('notifications.get', 'Get one notification.', idInput);
    tool('notifications.dismiss', 'Dismiss a notification on its source device.', idInput, true);
    tool(
        'notifications.send',
        'Queue an encrypted notification for your active Android device and send an FCM sync hint. queued is durable acceptance, not delivery. Requires fcm:send.',
        { device_id: uuid, title: required, body: str() },
        true,
    );
    tool('tasks.create', 'Create a TODO task with an optional HTTP/HTTPS url.', fields, true);
    tool(
        'tasks.update',
        'Update a TODO task. Omit url to keep its link; use null to remove it.',
        { ...idInput, ...patch(fields) },
        true,
    );
    tool('tasks.list', 'List TODO tasks ordered by due date and priority.', {
        limit,
        include_completed: bool(),
        include_deleted: bool(),
    });
    tool('tasks.get', 'Get one TODO task.', idInput);
    tool(
        'tasks.complete',
        'Complete or reopen a TODO task.',
        { ...idInput, completed: bool(true) },
        true,
    );
    tool('tasks.delete', 'Delete a TODO task.', idInput, true);
    tool('memos.add', 'Add a memo.', { body: required }, true);
    tool('memos.list', 'List recent memos.', { limit });
    tool(
        'alarms.create',
        'Create an Android alarm. auto mode: priority 0 = notification only, 1 = vibration only, 2/3 = sound and vibration. Explicit alert_mode overrides priority.',
        { device_id: optional(uuid), ...alarmFields },
        true,
    );
    tool(
        'alarms.update',
        'Edit an alarm, including enabled, priority and alert_mode. Omitted fields are preserved.',
        { ...idInput, ...patch(alarmFields) },
        true,
    );
    tool('alarms.list', 'List alarms.', { limit, include_deleted: bool() });
    tool('alarms.get', 'Get one alarm.', idInput);
    tool('alarms.delete', 'Cancel an alarm.', idInput, true);
    tool(
        'questions.create',
        'Ask an asynchronous question; later retrieve its answer.',
        {
            prompt: required,
            options,
            selection_mode: def(mode, 'single'),
            allow_text: bool(),
            target_device_id: def(nullable(uuid), null),
            expires_at: def(nullable(int(1)), null),
        },
        true,
    );
    tool('questions.get', 'Get an asynchronous question and its answer.', idInput);
    tool('questions.list', 'List asynchronous questions.', { limit, status: optional(status) });
    tool('questions.cancel', 'Cancel a pending question.', idInput, true);
    tool(
        'reports.create',
        'Create a Markdown report and notify Android devices.',
        {
            title: required,
            summary: def(str(), ''),
            body_markdown: required,
            severity: def(severity, 'normal'),
            severity_counts: optional(counts),
            period_start: def(nullable(int(-Number.MAX_SAFE_INTEGER)), null),
            period_end: def(nullable(int(-Number.MAX_SAFE_INTEGER)), null),
            report_date: optional(date),
        },
        true,
    );
    tool('reports.list', 'List reports, optionally filtered by severity or date.', {
        limit,
        severity: optional(severity),
        report_date: optional(date),
    });
    tool('reports.get', 'Get one report.', idInput);
    return tools;
}
