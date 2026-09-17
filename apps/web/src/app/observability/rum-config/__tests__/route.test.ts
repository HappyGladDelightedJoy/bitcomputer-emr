import { afterEach, describe, expect, it, vi } from 'vitest';
import { GET, dynamic } from '../route';

afterEach(() => vi.unstubAllEnvs());
describe('GET /observability/rum-config', () => {
  it('returns disabled without credentials and prohibits caching', async () => {
    vi.stubEnv('RUM_ENABLED', 'false');
    vi.stubEnv('RUM_CLIENT_TOKEN', 'private-placeholder');
    const response = GET();
    expect(dynamic).toBe('force-dynamic');
    expect(response.headers.get('cache-control')).toContain('no-store');
    expect(await response.json()).toEqual({ enabled: false });
  });
  it('reads runtime values on every request and never exposes unrelated environment variables', async () => {
    vi.stubEnv('RUM_ENABLED', 'true');
    vi.stubEnv('RUM_APPLICATION_ID', '12345678-1234-4234-8234-123456789abc');
    vi.stubEnv('RUM_CLIENT_TOKEN', 'pub' + 'a'.repeat(32));
    vi.stubEnv('RUM_SITE', 'ap1.datadoghq.com');
    vi.stubEnv('DATABASE_PASSWORD', 'must-not-be-exposed');
    expect(await GET().json()).toMatchObject({ enabled: true });
    expect(await GET().text()).not.toContain('must-not-be-exposed');
    vi.stubEnv('RUM_ENABLED', 'false');
    expect(await GET().json()).toEqual({ enabled: false });
  });
});
