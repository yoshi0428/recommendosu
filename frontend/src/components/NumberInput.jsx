import { useId } from "react";
import { Form } from "react-bootstrap";

/**
 * Labeled numeric form field for Advanced Settings controls.
 *
 * @param {object} props
 * @param {string} props.label - Visible field label.
 * @param {number | null | undefined} props.value - Current numeric value, or `null`/empty when unset.
 * @param {(value: number | null) => void} props.onChange - Called with the parsed number, or `emptyValue` when cleared.
 * @param {string | number} [props.step="any"] - HTML `step` attribute for numeric increments.
 * @param {number | null} [props.emptyValue=0] - Value emitted when the input is cleared (`null` for optional filters, `0` for weights).
 * @param {string} [props.className] - Optional CSS classes for the `Form.Group` wrapper.
 * @param {import("react").CSSProperties} [props.style] - Optional inline styles for the `Form.Group` wrapper.
 * @param {string} [props.labelClassName] - Optional CSS classes for the label element.
 * @returns {import("react").JSX.Element} Numeric input form group.
 */
function NumberInput({
  label,
  value,
  onChange,
  step = "any",
  emptyValue = 0,
  className,
  style,
  labelClassName,
}) {
  const id = useId();

  return (
    <Form.Group controlId={id} className={className} style={style}>
      <Form.Label className={labelClassName}>{label}</Form.Label>
      <Form.Control
        type="number"
        value={value ?? ""}
        step={step}
        onChange={(e) =>
          onChange(e.target.value === "" ? emptyValue : Number(e.target.value))
        }
      />
    </Form.Group>
  );
}

export default NumberInput;
