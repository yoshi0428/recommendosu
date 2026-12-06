import ContentPage, { MarkdownContent } from "../components/ContentPage";
import contactMd from "../content/contact.md?raw";
import termsMd from "../content/terms.md?raw";

const TERMS_SOURCE = `${termsMd}\n\n${contactMd}`;

/**
 * Static Terms of Service page rendered from Markdown content.
 *
 * @returns {import("react").JSX.Element} Terms of Service page layout.
 */
function Terms() {
  return (
    <ContentPage
      title="Terms of Service"
      subtitle="Effective: November 24, 2026"
      navLinks={[{ to: "/privacy", label: "Privacy Policy" }]}
    >
      <MarkdownContent>{TERMS_SOURCE}</MarkdownContent>
    </ContentPage>
  );
}

export default Terms;
