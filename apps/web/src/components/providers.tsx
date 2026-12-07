"use client";
import * as React from "react";
import { useTranslations } from "next-intl";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ThemeProvider } from "next-themes";
import { AuthProvider } from "@/lib/auth";
import { ApiError, ERROR_DETAILS, UNAVAILABLE, setErrorTranslator } from "@/lib/api";
import { BackendBanner } from "@/components/backend-banner";

export function Providers({ children }: { children: React.ReactNode }) {
  const te = useTranslations("errors");
  // Registered during render (idempotent) so even the first failed request is shown in the user's language.
  setErrorTranslator((e: ApiError) => {
    const key = ERROR_DETAILS[e.message];
    if (key && te.has(`detail.${key}`)) return te(`detail.${key}` as never);
    if (te.has(`code.${e.code}`)) return te(`code.${e.code}` as never);
    return null;
  });
  const [client] = React.useState(() => new QueryClient({ defaultOptions: { queries: {
    staleTime: 15_000, refetchOnWindowFocus: false,
    // Never retry while the API is down: the banner's single backoff probe handles recovery.
    retry: (count, e) => !(e instanceof ApiError && e.code === UNAVAILABLE) && count < 1,
  } } }));
  return (
    <ThemeProvider attribute="class" defaultTheme="dark" enableSystem>
      <QueryClientProvider client={client}>
        <BackendBanner />
        <AuthProvider>{children}</AuthProvider>
      </QueryClientProvider>
    </ThemeProvider>
  );
}
