import { parseRumConfig } from './config';
import { rumOptions } from './options';

let initialization: Promise<void> | undefined;

/** Duplicate React mounts share one initialization. Failure cannot break the EMR. */
export function initializeBrowserRum(): Promise<void> {
  if (typeof window === 'undefined') return Promise.resolve();
  if (!initialization) initialization = (async () => {
    const response = await fetch('/observability/rum-config', { cache: 'no-store', credentials: 'omit', redirect: 'error' });
    if (!response.ok) return;
    const config = parseRumConfig(await response.json());
    if (!config.enabled) return;
    const { datadogRum } = await import('@datadog/browser-rum');
    datadogRum.init(rumOptions(config, window.location.origin));
  })().catch(() => { /* No payloads or configuration are sent to the console. */ });
  return initialization;
}
