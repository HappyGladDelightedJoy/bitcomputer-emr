import { afterEach, describe, expect, it, vi } from 'vitest';
import { rumOptions } from '../options';
import { readPublicRumConfig } from '../config';

const { init } = vi.hoisted(() => ({ init: vi.fn() }));
vi.mock('@datadog/browser-rum', () => ({ datadogRum: { init } }));
const valid = readPublicRumConfig({ RUM_ENABLED: 'true', RUM_APPLICATION_ID: '12345678-1234-4234-8234-123456789abc', RUM_CLIENT_TOKEN: 'pub' + 'a'.repeat(32), RUM_SITE: 'ap1.datadoghq.com' });
afterEach(() => { vi.unstubAllGlobals(); vi.resetModules(); });

describe('browser RUM initialization', () => {
  it('does not initialize the SDK when disabled or when configuration is incomplete', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => ({ enabled: false }) }));
    const { initializeBrowserRum } = await import('../client');
    await initializeBrowserRum();
    expect(init).not.toHaveBeenCalled();
    expect(fetch).toHaveBeenCalledWith('/observability/rum-config', { cache: 'no-store', credentials: 'omit', redirect: 'error' });
  });
  it('initializes once across duplicate mounts and uses runtime configuration', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => valid }));
    const { initializeBrowserRum } = await import('../client');
    await Promise.all([initializeBrowserRum(), initializeBrowserRum()]);
    expect(init).toHaveBeenCalledTimes(1);
    expect(init.mock.calls[0][0].applicationId).toBe(valid.enabled && valid.applicationId);
  });
  it('does not throw or log payloads when configuration loading fails', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('private diagnostic')));
    const error = vi.spyOn(console, 'error'), warn = vi.spyOn(console, 'warn');
    const { initializeBrowserRum } = await import('../client');
    await expect(initializeBrowserRum()).resolves.toBeUndefined();
    expect(init).not.toHaveBeenCalled();
    expect(error).not.toHaveBeenCalled();
    expect(warn).not.toHaveBeenCalled();
    error.mockRestore(); warn.mockRestore();
  });
  it('keeps privacy switches off and injects only W3C tracing into approved same-origin APIs', () => {
    if (!valid.enabled) throw new Error('invalid test fixture');
    const options = rumOptions(valid, 'https://emr.example.test');
    // Unselected requests must remain independent server traces, not receive sampled=0.
    expect(options.traceContextInjection).toBe('sampled');
    expect(options).toMatchObject({ sessionReplaySampleRate: 0, trackUserInteractions: false, trackResourceHeaders: false, trackAnonymousUser: false, telemetrySampleRate: 0, profilingSampleRate: 0, propagateTraceBaggage: false, sessionPersistence: 'memory' });
    const rule = options.allowedTracingUrls![0] as { match: (url: string) => boolean; propagatorTypes: string[] };
    expect(rule.propagatorTypes).toEqual(['tracecontext']);
    expect(rule.match('https://emr.example.test/api/histories/42/set_diseases')).toBe(true);
    for (const path of ['/api/patients/get_patient_id', '/api/waiting/register', '/api/waiting/get_list', '/api/waiting/entry/42/complete', '/api/waiting/entry/42/hold', '/api/waiting/entry/42']) expect(rule.match('https://emr.example.test' + path)).toBe(true);
    for (const url of ['https://emr.example.test.evil.test/api/histories/42/set_diseases', 'https://emr.example.test/api/admin/users', 'https://emr.example.test/healthz', 'https://other.test/api/patients/get_all']) expect(rule.match(url)).toBe(false);
  });
});
