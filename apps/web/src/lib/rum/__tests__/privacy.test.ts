import { describe, expect, it } from 'vitest';
import { approvedResource, sanitizeRumEvent } from '../privacy';

const origin = 'https://emr.example.test';
const sensitive = '환자홍길동-9001011234567';
const view = () => ({ url: `${origin}/dashboard?patient=${sensitive}#${sensitive}`, referrer: `https://external.test/${sensitive}`, name: sensitive });
describe('RUM transmission privacy boundary', () => {
  it.each([
    ['/api/patients/get_patient_id', '/api/patients/get_patient_id'],
    ['/api/waiting/register', '/api/waiting/register'],
    ['/api/waiting/get_list', '/api/waiting/get_list'],
    ['/api/patients/search_patient/42', '/api/patients/search_patient/:id'],
    ['/api/histories/write_history', '/api/histories/write_history'],
    ['/api/diseases', '/api/diseases'],
    ['/api/diagnoses', '/api/diagnoses'],
    ['/api/histories/42/set_diseases', '/api/histories/:id/set_diseases'],
    ['/api/histories/42/set_diagnoses', '/api/histories/:id/set_diagnoses'],
    ['/api/histories/search_history/42', '/api/histories/search_history/:id'],
    ['/api/histories/42/get_diseases', '/api/histories/:id/get_diseases'],
    ['/api/histories/42/get_diagnoses', '/api/histories/:id/get_diagnoses'],
    ['/api/radiology/upload-and-analyze', '/api/radiology/upload-and-analyze'],
    ['/api/agent/prescription/recommend', '/api/agent/prescription/recommend'],
    ['/api/validation-jobs/123e4567-e89b-12d3-a456-426614174000', '/api/validation-jobs/:id'],
    ['/api/agent/prescription/feedback', '/api/agent/prescription/feedback'],
    ['/api/waiting/entry/42/complete', '/api/waiting/entry/:id/complete'],
    ['/api/waiting/entry/42/hold', '/api/waiting/entry/:id/hold'],
    ['/api/waiting/entry/42', '/api/waiting/entry/:id'],
    ['/api/agent/document/generate', '/api/agent/document/generate'],
    ['/api/certificate-jobs/123e4567-e89b-12d3-a456-426614174000', '/api/certificate-jobs/:id'],
    ['/api/agent/document/save', '/api/agent/document/save'],
    ['/api/agent/document/search', '/api/agent/document/search'],
  ])('retains only sanitized timing for the six workflow resource %s', (path, template) => {
    const event = { type: 'resource', view: view(), context: { patient: sensitive }, resource: { url: `${origin}${path}?patient=${sensitive}#${sensitive}`, status_code: 503, duration: 2000 } };
    expect(sanitizeRumEvent(event, origin)).toBe(true);
    expect(event.resource).toEqual({ url: origin + template, status_code: 503, duration: 2000 });
    expect(JSON.stringify(event)).not.toContain(sensitive);
  });
  it('rejects identifiers and actions outside the numeric waiting entry contract', () => {
    for (const path of [`/api/waiting/entry/${sensitive}/complete`, '/api/waiting/entry/42/unknown', '/api/waiting/entry/42/complete/extra']) expect(approvedResource(origin + path, origin)).toBeNull();
  });
  it('keeps only approved same-origin resource templates, stripping query and identifiers', () => {
    expect(approvedResource(`${origin}/api/histories/123/set_diseases?patient=${sensitive}`, origin)).toBe(`${origin}/api/histories/:id/set_diseases`);
    expect(approvedResource(`${origin}/api/validation-jobs/123e4567-e89b-12d3-a456-426614174000`, origin)).toBe(`${origin}/api/validation-jobs/:id`);
    expect(approvedResource(`${origin}/_next/static/chunks/abc.js?x=secret`, origin)).toBe(`${origin}/_next/static/:asset`);
    for (const url of [`https://evil.test/api/patients/get_all`, `${origin}.evil.test/api/patients/get_all`, `${origin}/storage/${sensitive}`, `${origin}/api/admin/users`, `${origin}/api/patients/${sensitive}`, `${origin}/api/histories/123/unknown`, 'data:text/plain,secret']) expect(approvedResource(url, origin)).toBeNull();
  });
  it('redacts every view including unknown views, because the SDK cannot discard view events', () => {
    const event = { type: 'view', view: { ...view(), performance: { lcp: { resource_url: `${origin}/storage/${sensitive}.png` } } }, context: { patient: sensitive } };
    expect(sanitizeRumEvent(event, origin)).toBe(true);
    expect(event.view.url).toBe(`${origin}/dashboard`);
    expect(event.view.referrer).toBe('');
    expect(event.view.name).toBe('/dashboard');
    expect(JSON.stringify(event)).not.toContain(sensitive);
    event.view.url = `${origin}/unknown/${sensitive}`;
    expect(sanitizeRumEvent(event, origin)).toBe(true);
    expect(event.view.url).toBe(`${origin}/untracked`);
  });
  it('preserves latency/status only after template sanitization and rejects unapproved resources', () => {
    const event = { type: 'resource', view: view(), context: { body: sensitive }, resource: { url: `${origin}/api/histories/42/get_diseases?name=${sensitive}`, status_code: 200, duration: 123 } };
    expect(sanitizeRumEvent(event, origin)).toBe(true);
    expect(event.resource.url).toBe(`${origin}/api/histories/:id/get_diseases`);
    expect(event.resource.duration).toBe(123);
    expect(JSON.stringify(event)).not.toContain(sensitive);
    event.resource.url = `https://external.test/${sensitive}`;
    expect(sanitizeRumEvent(event, origin)).toBe(false);
  });
  it('keeps only sanitized uncaught runtime errors, never console/body/custom error payloads', () => {
    const event = { type: 'error', view: view(), context: { patient: sensitive }, error: { source: 'source', type: 'TypeError', message: sensitive, stack: sensitive } };
    expect(sanitizeRumEvent(event, origin)).toBe(true);
    expect(event.error.message).toBe('Browser runtime error');
    expect(JSON.stringify(event)).not.toContain(sensitive);
    for (const error of [{ source: 'console' }, { source: 'custom' }, { source: 'network' }, { source: 'source', type: sensitive }, { ...event.error, causes: [{ message: sensitive }] }, { ...event.error, fingerprint: sensitive }]) expect(sanitizeRumEvent({ type: 'error', view: view(), error }, origin)).toBe(false);
  });
  it('discards automatic actions, custom events, and any resource with unexpected payload/header fields', () => {
    for (const type of ['action', 'long_task', 'vital', 'telemetry']) expect(sanitizeRumEvent({ type, view: view() }, origin)).toBe(false);
    for (const field of ['body', 'request_body', 'response', 'request_headers', 'response_headers']) expect(sanitizeRumEvent({ type: 'resource', view: view(), resource: { url: `${origin}/healthz`, [field]: sensitive } }, origin)).toBe(false);
    // LCP fields are editable for view events only; do not pretend mutation of
    // an unexpected nested resource/error field would survive SDK assembly.
    expect(sanitizeRumEvent({ type: 'resource', view: { ...view(), performance: { lcp: { resource_url: sensitive } } }, resource: { url: `${origin}/healthz` } }, origin)).toBe(false);
  });
  it('removes SDK performance-entry headers without discarding approved resource timing', () => {
    const event = { type: 'resource', view: view(), resource: { url: `${origin}/healthz`, duration: 20, response: { headers: { 'content-type': 'application/json', accidental: sensitive } }, request: { headers: { accidental: sensitive } } } };
    expect(sanitizeRumEvent(event, origin)).toBe(true);
    expect(event.resource.response.headers).toEqual({});
    expect(event.resource.request.headers).toEqual({});
    expect(event.resource.duration).toBe(20);
    expect(JSON.stringify(event)).not.toContain(sensitive);
  });
});
