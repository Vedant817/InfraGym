import type { Metadata } from "next";
import { GlobalDiscussion } from "@/components/global-discussion";

export const metadata: Metadata = { title: "Discussions" };

export default function DiscussionsPage() {
  return <GlobalDiscussion />;
}
