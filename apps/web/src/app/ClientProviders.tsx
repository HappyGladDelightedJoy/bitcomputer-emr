"use client";

import ThemeProvider from "@/components/theme/ThemeProvider";
import RumProvider from './RumProvider';

export default function ClientProviders({ children }: { children: React.ReactNode }) {
  return <ThemeProvider><RumProvider />{children}</ThemeProvider>;
}
