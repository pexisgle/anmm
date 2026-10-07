import type { Context } from 'hono';
import { html, raw } from 'hono/html';
import type { ContentfulStatusCode } from 'hono/utils/http-status';
import type { HttpEnv } from './context';

export function page(
    c: Context<HttpEnv>,
    title: string,
    content: string,
    status: ContentfulStatusCode = 200,
) {
    return c.html(
        html`<!doctype html><html lang="ja"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${title}</title><link rel="icon" type="image/svg+xml" href="/brand/anmm-icon.svg"><style>body{font:16px system-ui;background:#f5f7fa;color:#172435;margin:0;padding:28px}main{max-width:520px;margin:8vh auto;background:white;border-radius:20px;padding:28px}a,button{display:inline-block;padding:14px 20px;background:#175f75;color:white;border-radius:10px;text-decoration:none;border:0}.brand-icon{display:block;width:48px;height:48px;border-radius:12px;margin-bottom:20px}p{line-height:1.7}small{color:#536276}</style><main><img class="brand-icon" src="/brand/anmm-icon.svg" width="48" height="48" alt=""><h1>${title}</h1>${raw(content)}</main></html>`,
        status,
    );
}

export function escapeHtml(value: string): string {
    return String(html`${value}`);
}
