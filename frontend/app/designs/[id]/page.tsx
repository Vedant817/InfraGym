import type { Metadata } from "next";
import { DesignWorkspace } from "@/components/design-workspace";

export const metadata: Metadata = { title: "Design editor" };

export default async function DesignPage({ params, searchParams }: {
  params: Promise<{ id: string }>;
  searchParams: Promise<{ problem?: string | string[] }>;
}) {
  const { id } = await params;
  const query = await searchParams;
  const problemId = Array.isArray(query.problem) ? query.problem[0] : query.problem;
  return <DesignWorkspace key={id} id={id} problemId={problemId} />;
}
