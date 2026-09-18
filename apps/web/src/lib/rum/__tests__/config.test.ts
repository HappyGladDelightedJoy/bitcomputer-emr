import { describe, expect, it } from 'vitest';
import { parseRumConfig, readPublicRumConfig } from '../config';

// Format-only test fixtures. These are not Datadog credentials.
const credentials = { RUM_ENABLED: 'true', RUM_APPLICATION_ID: '12345678-1234-4234-8234-123456789abc', RUM_CLIENT_TOKEN: 'pub' + 'a'.repeat(32), RUM_SITE: 'ap1.datadoghq.com' };
describe('public RUM runtime configuration', () => {
  it('is disabled by default and never returns partial credentials or unrelated secrets', () => {
    for (const env of [{}, { ...credentials, RUM_ENABLED: 'false' }, { ...credentials, RUM_APPLICATION_ID: '' }, { ...credentials, RUM_CLIENT_TOKEN: '' }, { ...credentials, RUM_SITE: 'evil.test' }]) {
      expect(readPublicRumConfig({ ...env, DATABASE_PASSWORD: 'private' })).toEqual({ enabled: false });
    }
  });
  it('accepts complete explicitly enabled AP1 client configuration only', () => {
    expect(readPublicRumConfig(credentials)).toEqual({ enabled: true, applicationId: credentials.RUM_APPLICATION_ID, clientToken: credentials.RUM_CLIENT_TOKEN, site: 'ap1.datadoghq.com', service: 'frontend', env: 'prod' });
  });
  it('rejects server API keys, placeholders, disabled responses, and malformed browser responses', () => {
    for (const token of ['a'.repeat(32), '<CLIENT_TOKEN>', 'pubsecret with spaces', '']) expect(readPublicRumConfig({ ...credentials, RUM_CLIENT_TOKEN: token })).toEqual({ enabled: false });
    for (const value of [null, true, [], 'enabled', { enabled: true }, { ...readPublicRumConfig(credentials), enabled: 'true' }]) expect(parseRumConfig(value)).toEqual({ enabled: false });
  });
});
