import { Fragment } from "react";
import { Link } from "react-router-dom";
import { Markdown } from "@tanstack/markdown/react";
import { autolinksExtension } from "@tanstack/markdown/extensions/autolinks";

import PageShell from "./PageShell";
import "./ContentPage.css";

const AUTOLINK_EXTENSIONS = [autolinksExtension()];

function MarkdownLink({ href = "", children, ...props }) {
  if (href.startsWith("/")) {
    return (
      <Link to={href} {...props}>
        {children}
      </Link>
    );
  }

  return (
    <a href={href} target="_blank" rel="noopener noreferrer" {...props}>
      {children}
    </a>
  );
}

function MarkdownTable({ children, ...props }) {
  return (
    <div className="table-responsive my-3">
      <table className="table mb-0" {...props}>
        {children}
      </table>
    </div>
  );
}

const BLOCK_COMPONENTS = {
  a: MarkdownLink,
  table: MarkdownTable,
};

// Replace block <p> wrappers with Fragment so single-line Markdown strings
// (e.g. changelog <li> items) render valid inline content without paragraph margins.
const INLINE_COMPONENTS = {
  ...BLOCK_COMPONENTS,
  p: ({ children }) => <Fragment>{children}</Fragment>,
};

/**
 * Renders Markdown text with router-aware internal links and responsive Bootstrap tables.
 *
 * @param {object} props
 * @param {string} props.children - Raw Markdown source.
 * @param {boolean} [props.autolinks=false] - Enables automatic URL linking.
 * @param {boolean} [props.inline=false] - Strips outer `<p>` tags for inline contexts.
 * @returns {import("react").JSX.Element} Rendered Markdown elements.
 */
export function MarkdownContent({ children, autolinks = false, inline = false }) {
  return (
    <Markdown
      components={inline ? INLINE_COMPONENTS : BLOCK_COMPONENTS}
      extensions={autolinks ? AUTOLINK_EXTENSIONS : undefined}
    >
      {children}
    </Markdown>
  );
}

/**
 * Shared layout shell for static informational pages (About, Changelog, Terms, Privacy).
 *
 * @param {object} props
 * @param {Array<{ to: string, label: string }>} [props.navLinks=[]] - Secondary navigation links shown beside the back button.
 * @param {string} [props.title] - Page heading.
 * @param {string} [props.subtitle] - Optional secondary line beneath the title (e.g. effective date).
 * @param {import("react").ReactNode} props.children - Page body rendered inside `.markdown-body`.
 * @returns {import("react").JSX.Element} Content page layout.
 */
function ContentPage({ navLinks = [], title, subtitle, children }) {
  return (
    <PageShell>
      <nav className="page-nav mb-4" aria-label="Pages">
        <Link to="/" className="btn btn-outline-secondary">
          <span className="page-nav-long">Back to&nbsp;</span>
          Recommendations
        </Link>
        {navLinks.map(({ to, label }) => (
          <Link key={to} to={to} className="btn btn-outline-secondary">
            {label}
          </Link>
        ))}
      </nav>

      {title && <h1 className="h2 mb-1">{title}</h1>}
      {subtitle && <p className="text-body-secondary mb-4">{subtitle}</p>}

      <article className="markdown-body">{children}</article>
    </PageShell>
  );
}

export default ContentPage;
