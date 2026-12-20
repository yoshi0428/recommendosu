// Tests for pages/Terms.tsx and pages/Privacy.tsx, and for the links to them.

import { render, screen } from "@testing-library/react";
import type { ComponentType, ReactElement } from "react";
import { MemoryRouter } from "react-router-dom";
import { describe, expect, it } from "vitest";

import AuthScreen from "@/components/AuthScreen";
import About from "@/pages/About";
import Privacy from "@/pages/Privacy";
import Terms from "@/pages/Terms";

const renderInRouter = (ui: ReactElement) => render(<MemoryRouter>{ui}</MemoryRouter>);

describe.each<[string, ComponentType, string, string]>([
  ["Terms of Service", Terms, "Privacy Policy", "/privacy"],
  ["Privacy Policy", Privacy, "Terms of Service", "/terms"],
])("%s", (title, Page, otherTitle, otherPath) => {
  it("shows its title and links to the other page", () => {
    renderInRouter(<Page />);

    expect(screen.getByRole("heading", { level: 1 })).toHaveTextContent(title);
    const links = screen.getAllByRole("link", { name: otherTitle });
    expect(links.map((link) => link.getAttribute("href"))).toContain(otherPath);
  });
});

it.each<[string, ComponentType]>([
  ["login screen", AuthScreen],
  ["About page", About],
])("the %s links to both pages", (_, Page) => {
  renderInRouter(<Page />);

  expect(screen.getByRole("link", { name: "Terms of Service" })).toHaveAttribute(
    "href",
    "/terms"
  );
  expect(screen.getByRole("link", { name: "Privacy Policy" })).toHaveAttribute(
    "href",
    "/privacy"
  );
});

it("renders the Privacy Policy stored-data Markdown table and Contact section", () => {
  renderInRouter(<Privacy />);

  expect(screen.getByRole("table")).toBeInTheDocument();
  expect(screen.getByRole("columnheader", { name: "What" })).toBeInTheDocument();
  expect(screen.getByRole("heading", { name: "Contact" })).toBeInTheDocument();
  const external = screen.getByRole("link", { name: "GitHub issues" });
  expect(external).toHaveAttribute("target", "_blank");
  expect(external).toHaveAttribute("rel", "noopener noreferrer");
});
