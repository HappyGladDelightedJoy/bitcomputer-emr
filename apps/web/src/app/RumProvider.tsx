'use client';

import { useEffect } from 'react';
import { initializeBrowserRum } from '@/lib/rum/client';

export default function RumProvider() {
  useEffect(() => { void initializeBrowserRum(); }, []);
  return null;
}
