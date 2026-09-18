import { NextResponse } from 'next/server';
import { readPublicRumConfig } from '@/lib/rum/config';

// /api is routed directly to Spring by the production Gateway.
export const dynamic = 'force-dynamic';
export function GET() {
  return NextResponse.json(readPublicRumConfig(process.env), {
    headers: { 'Cache-Control': 'no-store, max-age=0', 'X-Content-Type-Options': 'nosniff' },
  });
}
