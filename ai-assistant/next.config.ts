import type { NextConfig } from 'next';

const nextConfig: NextConfig = {
  serverExternalPackages: [
    '@earendil-works/pi-agent-core',
    '@earendil-works/pi-ai',
    '@earendil-works/pi-schema',
    '@langchain/langgraph',
    '@langchain/core',
  ],
};

export default nextConfig;
