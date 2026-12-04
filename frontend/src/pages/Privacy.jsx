import ContentPage, { MarkdownContent } from "../components/ContentPage";
import contactMd from "../content/contact.md?raw";
import privacyMd from "../content/privacy.md?raw";

const PRIVACY_SOURCE = `${privacyMd}\n\n${contactMd}`;

function Privacy() {
  return (
    <ContentPage
      title="Privacy Policy"
      subtitle="Effective: November 24, 2026"
      navLinks={[{ to: "/terms", label: "Terms of Service" }]}
    >
      <MarkdownContent>{PRIVACY_SOURCE}</MarkdownContent>
    </ContentPage>
  );
}

export default Privacy;
