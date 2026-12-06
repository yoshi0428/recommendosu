import { Container } from "react-bootstrap";

/**
 * Shared dark full-height container wrapper used by static, auth, loading, and error screens.
 *
 * @param {object} props
 * @param {string} [props.className=""] - Extra classes applied to the outer full-height wrapper.
 * @param {string} [props.containerClassName=""] - Extra classes applied to the inner Bootstrap `Container`.
 * @param {import("react").ReactNode} props.children - Page content.
 * @returns {import("react").JSX.Element} Styled full-viewport page wrapper.
 */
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
