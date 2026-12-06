import { useQuery } from "@tanstack/react-query";
import { Alert, Spinner } from "react-bootstrap";

import { getChangelog } from "../api/client";
import ContentPage, { MarkdownContent } from "../components/ContentPage";

// "2026-11-01" -> "November 1, 2026". The date is parsed and shown as UTC, so
// the day does not change with the time zone of the visitor.
const formatDate = (date) =>
  new Date(`${date}T00:00:00Z`).toLocaleDateString("en-US", {
    year: "numeric",
    month: "long",
    day: "numeric",
    timeZone: "UTC",
  });

/**
 * Public changelog page backed by `GET /api/v1/changelog`.
 *
 * @returns {import("react").JSX.Element} Changelog page layout.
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

        {entries?.map((entry) => (
          <section
            key={`${entry.date}-${entry.title}`}
            className="mb-4 pb-3 border-bottom border-secondary-subtle"
          >
            <h3 className="h5 mt-0 mb-1">{entry.title}</h3>
            <div className="text-body-secondary small mb-2">
              <time dateTime={entry.date}>{formatDate(entry.date)}</time>
            </div>
            <ul className="mb-0">
              {entry.changes.map((change, index) => (
                <li key={index}>
                  <MarkdownContent autolinks inline>
                    {change}
                  </MarkdownContent>
                </li>
              ))}
            </ul>
          </section>
        ))}
      </div>
    </ContentPage>
  );
}

export default Changelog;
