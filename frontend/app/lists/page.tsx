import type { Metadata } from "next";
import { SavedList } from "@/components/saved-list";

export const metadata: Metadata = { title: "My lists" };

export default function ListsPage() {
  return <SavedList />;
}
