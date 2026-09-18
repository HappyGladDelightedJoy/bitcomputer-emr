import type { RumInitConfiguration } from '@datadog/browser-rum';
import type { PublicRumConfig } from './config';
import { approvedResource, sanitizeRumEvent } from './privacy';

export function rumOptions(config: Extract<PublicRumConfig, { enabled: true }>, origin: string): RumInitConfiguration {
  return {
    applicationId: config.applicationId, clientToken: config.clientToken, site: config.site,
    service: config.service, env: config.env,
    sessionSampleRate: 10,
    sessionReplaySampleRate: 0,
    startSessionReplayRecordingManually: true,
    defaultPrivacyLevel: 'mask',
    trackUserInteractions: false,
    enablePrivacyForActionName: true,
    trackResources: true,
    trackResourceHeaders: false,
    trackLongTasks: false, // View events still carry page performance metrics.
    trackAnonymousUser: false,
    sessionPersistence: 'memory',
    storeContextsAcrossPages: false,
    profilingSampleRate: 0,
    telemetrySampleRate: 0,
    compressIntakeRequests: false,
    propagateTraceBaggage: false,
    allowedTracingUrls: [{ match: (url: string) => Boolean(approvedResource(url, origin)?.startsWith(origin + '/api/')), propagatorTypes: ['tracecontext'] }],
    traceSampleRate: 10,
    // Do not send sampled=0 to the existing parent-based server sampler.
    // Non-selected requests keep the server's own root sampling policy.
    traceContextInjection: 'sampled',
    beforeSend: event => sanitizeRumEvent(event, origin),
  };
}
