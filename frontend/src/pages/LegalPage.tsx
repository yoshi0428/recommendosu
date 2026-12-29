import ContentPage, { MarkdownContent } from "../components/ContentPage";
import contactMd from "../content/contact.md?raw";
import privacyMd from "../content/privacy.md?raw";
import termsMd from "../content/terms.md?raw";

const EFFECTIVE_DATE = "Effective: December 28, 2026";

interface LegalPageConfig {
  title: string;
  otherPath: string;
  otherLabel: string;
  body: string;
}

const LEGAL_PAGES: Record<"terms" | "privacy", LegalPageConfig> = {
  terms: {
    title: "Terms of Service",
    otherPath: "/privacy",
    otherLabel: "Privacy Policy",
    body: `${termsMd}\n\n${contactMd}`,
  },
  privacy: {
    title: "Privacy Policy",
    otherPath: "/terms",
    otherLabel: "Terms of Service",
    body: `${privacyMd}\n\n${contactMd}`,
  },
};

function LegalPage({ kind }: Readonly<{ kind: "terms" | "privacy" }>) {
  const { title, otherPath, otherLabel, body } = LEGAL_PAGES[kind];
  return (
    <ContentPage
      title={title}
      subtitle={EFFECTIVE_DATE}
      navLinks={[{ to: otherPath, label: otherLabel }]}
    >
      <MarkdownContent>{body}</MarkdownContent>
    </ContentPage>
  );
}

export const Terms = () => <LegalPage kind="terms" />;
export const Privacy = () => <LegalPage kind="privacy" />;
export default LegalPage;
