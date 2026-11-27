import type { Metadata } from 'next';
import './globals.css';

export const metadata: Metadata = {
  title: 'OBS AI 操控副驾驶 · obs-live-overlay-kit',
  description:
    '基于 Pi Agent + LangGraph 审批流 + Vercel AI SDK + Supabase 的 OBS 直播插件自然语言操控助手',
};

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html lang="zh-CN">
      <body>{children}</body>
    </html>
  );
}
