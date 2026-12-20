import type { ReactNode } from "react";
import { Container } from "react-bootstrap";

export interface PageShellProps {
  className?: string;
  containerClassName?: string;
  children: ReactNode;
}

/**
 * Shared dark full-height container wrapper used by static, auth, loading, and error screens.
 */
function PageShell({
  className = "",
  containerClassName = "",
  children,
}: Readonly<PageShellProps>) {
  return (
    <div className={`bg-dark text-light min-vh-100 ${className}`.trim()}>
      <Container className={`py-5 ${containerClassName}`.trim()}>
        {children}
      </Container>
    </div>
  );
}

export default PageShell;
