import type { Metadata } from "next";
import { ProblemProposal } from "@/components/problem-proposal";

export const metadata: Metadata = { title: "Propose a problem" };

export default async function NewProblemPage({ searchParams }: { searchParams: Promise<{ edit?: string | string[] }> }) {
  const params = await searchParams;
  const edit = Array.isArray(params.edit) ? params.edit[0] : params.edit;
  return <ProblemProposal key={edit ?? "new"} editId={edit} />;
}
