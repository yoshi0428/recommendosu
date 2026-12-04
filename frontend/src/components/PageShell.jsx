import { Container } from "react-bootstrap";

// Shared dark full-height page wrapper used by static pages, auth, loading, and error screens.
function PageShell({ className = "", containerClassName = "", children }) {
  return (
    <div className={`bg-dark text-light min-vh-100 ${className}`.trim()}>
      <Container className={`py-5 ${containerClassName}`.trim()}>
        {children}
      </Container>
    </div>
  );
}

export default PageShell;
