type Fields = Record<string, unknown>;
const fields = (value: unknown): Fields => value && typeof value === 'object' && !Array.isArray(value) ? value as Fields : {};
const pages = new Set(['/', '/login', '/signup', '/dashboard', '/evaluation']);
const staticResources = new Set([
  '/healthz', '/api/patients/get_all', '/api/patients/get_patient_id', '/api/patients/doctors',
  '/api/waiting/register', '/api/waiting/get_list', '/api/depts', '/api/diseases', '/api/diagnoses',
  '/api/histories/write_history', '/api/agent/prescription/recommend', '/api/agent/prescription/feedback',
  '/api/agent/document/generate', '/api/agent/document/evaluate', '/api/agent/document/save', '/api/agent/document/search',
  '/api/radiology/upload-and-analyze',
]);
const runtimeErrorTypes = new Set(['Error', 'TypeError', 'ReferenceError', 'SyntaxError', 'RangeError', 'URIError', 'EvalError']);

function sameOriginUrl(raw: unknown, origin: string): URL | null {
  if (typeof raw !== 'string') return null;
  try {
    const url = new URL(raw, origin);
    return url.origin === origin && !url.username && !url.password && /^https?:$/.test(url.protocol) ? url : null;
  } catch { return null; }
}

/** Explicit application routes only; raw identifiers are never returned. */
export function approvedResource(raw: unknown, origin: string): string | null {
  const url = sameOriginUrl(raw, origin);
  if (!url) return null;
  const path = url.pathname;
  if (staticResources.has(path)) return origin + path;
  if (/^\/_next\/static\/[a-zA-Z0-9_./-]+$/.test(path)) return origin + '/_next/static/:asset';
  if (/^\/api\/patients\/search_patient\/\d+$/.test(path)) return origin + '/api/patients/search_patient/:id';
  const waiting = path.match(/^\/api\/waiting\/entry\/\d+(\/(?:complete|hold))?$/);
  if (waiting) return origin + '/api/waiting/entry/:id' + (waiting[1] || '');
  if (/^\/api\/histories\/search_history\/\d+$/.test(path)) return origin + '/api/histories/search_history/:id';
  const history = path.match(/^\/api\/histories\/\d+\/(set_diseases|set_diagnoses|get_diseases|get_diagnoses)$/);
  if (history) return origin + '/api/histories/:id/' + history[1];
  const job = path.match(/^\/api\/(validation-jobs|certificate-jobs)\/(?:\d+|[a-f\d]{8}-[a-f\d]{4}-[a-f\d]{4}-[a-f\d]{4}-[a-f\d]{12})$/i);
  return job ? origin + '/api/' + job[1] + '/:id' : null;
}

/** Only documented, SDK-editable fields are changed. Unsupported events fail closed. */
export function sanitizeRumEvent(input: unknown, origin: string): boolean {
  const event = fields(input), view = fields(event.view);
  const url = sameOriginUrl(view.url, origin);
  const page = url && pages.has(url.pathname) ? url.pathname : '/untracked';
  view.url = origin + page;
  view.name = page;
  view.referrer = '';
  event.view = view;
  event.context = {};
  if (event.type === 'view') {
    const lcp = fields(fields(view.performance).lcp);
    if ('resource_url' in lcp) lcp.resource_url = approvedResource(lcp.resource_url, origin) || origin + '/redacted-resource';
    return true; // Datadog does not support dropping view events.
  }
  if (view.performance !== undefined) return false;
  if (event.type === 'resource') {
    const resource = fields(event.resource);
    if (['body', 'request_body', 'response_body', 'request_headers', 'response_headers', 'graphql', 'websocket'].some(key => resource[key] !== undefined)) return false;
    // SDK 7.13 can add PerformanceResourceTiming.contentType even when header
    // tracking is off. These two header maps are editable by beforeSend.
    for (const key of ['request', 'response']) {
      if (resource[key] === undefined) continue;
      const container = resource[key];
      if (!container || typeof container !== 'object' || Array.isArray(container)
        || Object.keys(container).some(name => name !== 'headers')) return false;
      (container as Fields).headers = {};
    }
    const safeUrl = approvedResource(resource.url, origin);
    if (!safeUrl) return false;
    resource.url = safeUrl;
    return true;
  }
  if (event.type === 'error') {
    const error = fields(event.error);
    // Console/handled/custom errors can hold Axios bodies and clinical objects.
    if (error.source !== 'source' || !runtimeErrorTypes.has(String(error.type))
      || ['causes', 'component_stack', 'resource', 'csp', 'fingerprint'].some(key => error[key] !== undefined)) return false;
    error.message = 'Browser runtime error';
    error.stack = '[redacted]';
    if (error.handling_stack !== undefined) error.handling_stack = '[redacted]';
    return true;
  }
  return false;
}
