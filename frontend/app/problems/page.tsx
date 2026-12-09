import type { Metadata } from "next";
import { ProblemCatalog } from "@/components/problem-catalog";

export const metadata: Metadata = { title: "Problems" };

export default function ProblemsPage() {
  return <ProblemCatalog />;
}
