import type { Metadata } from "next";
import { ProblemWorkspace } from "@/components/problem-workspace";

export const metadata: Metadata = { title: "Problem" };

export default async function ProblemPage({ params }: { params: Promise<{ slug: string }> }) {
  const { slug } = await params;
  return <ProblemWorkspace key={slug} slug={slug} />;
}
