import ContentPage, { MarkdownContent } from "../components/ContentPage";
import aboutMd from "../content/about.md?raw";

/**
 * Static About page rendered from Markdown content.
 *
 * @returns {import("react").JSX.Element} About page layout.
 */
function About() {
  return (
    <ContentPage title="About" navLinks={[{ to: "/changelog", label: "Changelog" }]}>
      <MarkdownContent>{aboutMd}</MarkdownContent>

      <div className="my-4">
        <img
          src="GoT80k9H6Gd1x.gif"
          alt="quagsire"
          width="640"
          height="542"
          // 2MB, at the bottom of the page. Load it only when the user scrolls near it.
          loading="lazy"
          className="img-fluid d-block mx-auto"
          style={{ maxWidth: "400px" }}
        />
      </div>
    </ContentPage>
  );
}

export default About;
