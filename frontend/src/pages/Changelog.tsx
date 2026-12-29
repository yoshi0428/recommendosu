import { useQuery } from "@tanstack/react-query";
import { Alert, Spinner } from "react-bootstrap";

import { getChangelog } from "../api/client";
import ContentPage, { MarkdownContent } from "../components/ContentPage";
import { formatUtcDate } from "../utils/recommendation";

const TECHNICAL_NOTES_HEADING = /^###[ \t]+Technical notes[ \t]*$/im;

function splitTechnicalNotes(body: string): {
  main: string;
  technicalNotes: string | null;
} {
  const match = TECHNICAL_NOTES_HEADING.exec(body);
  if (!match) {
    return { main: body, technicalNotes: null };
  }
  const main = body.slice(0, match.index).trimEnd();
  const technicalNotes = body.slice(match.index + match[0].length).trim();
  return {
    main,
    technicalNotes: technicalNotes.length > 0 ? technicalNotes : null,
  };
}

/**
 * Public changelog page backed by `GET /api/v1/changelog`.
 */
function Changelog() {
  const {
    data: entries,
    error,
    isPending,
  } = useQuery({
    queryKey: ["changelog"],
    queryFn: getChangelog,
    staleTime: 5 * 60_000,
  });

  return (
    <ContentPage title="Changelog" navLinks={[{ to: "/about", label: "About" }]}>
      <div className="mt-4">
        {error && <Alert variant="danger">{error.message}</Alert>}

        {!error && isPending && <Spinner animation="border" />}

        {entries?.length === 0 && <p>No changes posted yet.</p>}

        {entries?.map((entry) => {
          const { main, technicalNotes } = splitTechnicalNotes(entry.body);
          return (
            <section
              key={`${entry.date}-${entry.title}`}
              className="changelog-entry mb-4 pb-3 border-bottom border-secondary-subtle"
            >
              <h2 className="changelog-entry-title mt-0 mb-1">{entry.title}</h2>
              <div className="text-body-secondary small mb-3">
                <time dateTime={entry.date}>
                  {formatUtcDate(entry.date, "long") ?? entry.date}
                </time>
              </div>
              {main && <MarkdownContent autolinks>{main}</MarkdownContent>}
              {technicalNotes && (
                <details className="changelog-tech-notes mt-3">
                  <summary className="changelog-tech-notes-summary">
                    Technical notes
                  </summary>
                  <div className="changelog-tech-notes-body">
                    <MarkdownContent autolinks>{technicalNotes}</MarkdownContent>
                  </div>
                </details>
              )}
            </section>
          );
        })}
      </div>
    </ContentPage>
  );
}

export default Changelog;
