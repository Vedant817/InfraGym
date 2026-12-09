import type { NextConfig } from "next";

const nextConfig: NextConfig = {
  // The repository root is the workspace; without this Turbopack walks up to the
  // user's home directory, finds an unrelated package-lock.json and warns on every
  // build. Pinning the root keeps the build graph inside this project.
  turbopack: { root: process.cwd() },
  // Emits a self-contained server for the container image. See
  // infrastructure/docker/Dockerfile.frontend.
  output: "standalone",
  poweredByHeader: false,
  reactStrictMode: true,
};

export default nextConfig;
