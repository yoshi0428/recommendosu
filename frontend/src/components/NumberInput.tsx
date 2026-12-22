import { type CSSProperties, useId } from "react";
import { Form } from "react-bootstrap";

export interface NumberInputProps<TEmpty extends number | null = number> {
  label: string;
  value: number | null | undefined;
  onChange: (value: number | TEmpty) => void;
  step?: string | number;
  emptyValue?: TEmpty;
  className?: string;
  style?: CSSProperties;
  labelClassName?: string;
}

/**
 * Labeled numeric form field for Advanced Settings controls.
 */
function NumberInput<TEmpty extends number | null = number>({
  label,
  value,
  onChange,
  step = "any",
  emptyValue = 0 as TEmpty,
  className,
  style,
  labelClassName,
}: Readonly<NumberInputProps<TEmpty>>) {
  const id = useId();

  return (
    <Form.Group controlId={id} className={className} style={style}>
      <Form.Label className={labelClassName ?? "small mb-1"}>{label}</Form.Label>
      <Form.Control
        size="sm"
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
