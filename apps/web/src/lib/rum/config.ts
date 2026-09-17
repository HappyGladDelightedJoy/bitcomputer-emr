export type PublicRumConfig = { enabled: false } | {
  enabled: true;
  applicationId: string;
  clientToken: string;
  site: 'ap1.datadoghq.com';
  service: 'frontend';
  env: 'prod';
};

/** Public client credentials only. Never spread process.env into this response. */
export function parseRumConfig(input: unknown): PublicRumConfig {
  if (!input || typeof input !== 'object') return { enabled: false };
  const value = input as Record<string, unknown>;
  if (value.enabled !== true || value.site !== 'ap1.datadoghq.com'
    || typeof value.applicationId !== 'string'
    || !/^[a-f\d]{8}-[a-f\d]{4}-[a-f\d]{4}-[a-f\d]{4}-[a-f\d]{12}$/i.test(value.applicationId)
    || /^0{8}-0{4}-0{4}-0{4}-0{12}$/.test(value.applicationId)
    || typeof value.clientToken !== 'string'
    || !/^pub[a-zA-Z0-9]{16,128}$/.test(value.clientToken)) return { enabled: false };
  return { enabled: true, applicationId: value.applicationId, clientToken: value.clientToken, site: 'ap1.datadoghq.com', service: 'frontend', env: 'prod' };
}

export function readPublicRumConfig(env: Record<string, string | undefined>): PublicRumConfig {
  return parseRumConfig({ enabled: env.RUM_ENABLED === 'true', applicationId: env.RUM_APPLICATION_ID, clientToken: env.RUM_CLIENT_TOKEN, site: env.RUM_SITE });
}
