import { useMemo, useState, type FormEvent, type ReactNode } from 'react';
import { useInRouterContext } from 'react-router-dom';
import type { EntryAttributes, FormDefinition, FormField } from '@dsp/shared';
import { getAttr, isFieldWritable, normalizeValues, validateFormValues, type ValidationMode } from '@dsp/shared';
import { ApiError } from '../api/client';
import { useFieldOptions, useOptionLabels, type Values } from '../api/hooks';
import { FieldInput } from './FieldInput';
import { Alert, Button, FormRow } from './ui';
import { UnsavedGuard } from './UnsavedGuard';

export function groupBySection(fields: FormField[]): { section: string; fields: FormField[] }[] {
  const groups: { section: string; fields: FormField[] }[] = [];
  for (const f of fields) {
    const section = f.section?.trim() || '';
    let g = groups.find((x) => x.section === section);
    if (!g) groups.push((g = { section, fields: [] }));
    g.fields.push(f);
  }
  return groups;
}

function initialValues(form: FormDefinition, entry?: EntryAttributes): Values {
  const out: Values = {};
  for (const f of form.fields) {
    const key = f.attribute.toLowerCase();
    out[key] = entry ? [...getAttr(entry, key)] : [...(f.defaultValues ?? [])];
  }
  return out;
}

const sameValues = (a: string[], b: string[]) => {
  const x = normalizeValues(a);
  const y = normalizeValues(b);
  return x.length === y.length && x.every((v, i) => v === y[i]);
};

function ConnectedField({
  definitionId,
  field,
  values,
  onChange,
  disabled,
  editable,
  error,
}: {
  definitionId: string;
  field: FormField;
  values: string[];
  onChange: (v: string[]) => void;
  disabled: boolean;
  /** The user can set this field: only then are a directory drop down's options listed (the server refuses others). */
  editable: boolean;
  error?: string;
}) {
  const src = field.widget === 'dropdown' && field.dropdown?.type === 'ldap' ? field.dropdown : undefined;
  const isLdap = !!src;
  const searchMode = src?.mode === 'search';
  const q = useFieldOptions(definitionId, field.id, isLdap && !searchMode && !!definitionId && editable);
  // Labels of the current values (they may not be among the options loaded up front).
  const labels = useOptionLabels(definitionId, field.id, values, isLdap && !!definitionId);
  // Long lists (more than their limit) are searched as you type too.
  const typeAhead = isLdap && editable && (searchMode || !!q.data?.truncated);
  const options = useMemo(() => {
    if (field.dropdown?.type === 'static') return field.dropdown.options;
    const listed = q.data?.options ?? [];
    const extra = (labels.data?.options ?? []).filter((o) => !listed.some((x) => x.value === o.value));
    return [...listed, ...extra];
  }, [field.dropdown, q.data, labels.data]);
  const id = `field-${field.id}`;
  return (
    <FormRow
      label={field.label}
      htmlFor={id}
      required={field.required && !disabled}
      hint={
        <>
          {field.helpText}
          {q.isError && <span className="text-danger"> Could not load options.</span>}
        </>
      }
      error={error}
    >
      <FieldInput
        id={id}
        field={field}
        values={values}
        onChange={onChange}
        options={options}
        optionsLoading={isLdap && !searchMode && q.isLoading}
        directorySearch={typeAhead ? { definitionId, minChars: src?.minChars ?? (searchMode ? 2 : 1) } : undefined}
        disabled={disabled}
        invalid={!!error}
      />
    </FormRow>
  );
}

export interface EntryFormProps {
  definitionId: string;
  form: FormDefinition;
  mode: ValidationMode;
  entry?: EntryAttributes;
  submitLabel?: string;
  submitting?: boolean;
  error?: unknown;
  /**
   * The values to save; on update, also what each of them held when the form opened, so the
   * server can refuse a save over a field someone else changed meanwhile (ENT-11).
   */
  onSubmit: (values: Values, expected?: Values) => void;
  onCancel?: () => void;
  /** A form shown to try it out (the form builder's preview): what is typed into it is not work to lose. */
  preview?: boolean;
  /** Extra controls rendered above the fields (e.g. container picker). */
  header?: ReactNode;
  /** Hide fields the user cannot change instead of showing them disabled. */
  hideReadOnly?: boolean;
}

/**
 * Renders a form definition for create / update / self-service editing, validates with the
 * same rules as the server and submits only changed attributes on update.
 */
export function EntryForm({ definitionId, form, mode, entry, submitLabel, submitting, error, onSubmit, onCancel, header, hideReadOnly, preview }: EntryFormProps) {
  // The values the form was opened with: what is sent is what differs from them. Fixed for the
  // form's life, so a refetch of the entry (someone else's change) is never sent back as an edit.
  const [initial, setInitial] = useState<Values>(() => initialValues(form, entry));
  const [values, setValues] = useState<Values>(initial);
  const latest = useMemo(() => initialValues(form, entry), [form, entry]);
  // Both comparisons read every value of every field: once per change of what they compare, not
  // on every render (each keystroke in any field is one; P2-FEC-02).
  const changedElsewhere = useMemo(
    () => mode !== 'create' && form.fields.some((f) => !sameValues(latest[f.attribute.toLowerCase()] ?? [], initial[f.attribute.toLowerCase()] ?? [])),
    [mode, form, latest, initial],
  );
  const [clientErrors, setClientErrors] = useState<Record<string, string>>({});
  const [touched, setTouched] = useState(false);

  const serverErrors = error instanceof ApiError ? (error.details ?? {}) : {};
  const errors = { ...serverErrors, ...clientErrors };

  const visible = form.fields.filter((f) => {
    const writable = isFieldWritable(form, f, mode);
    if (mode === 'create') return writable;
    return writable || !hideReadOnly;
  });

  const dirty = useMemo(
    () => form.fields.some((f) => !sameValues(values[f.attribute.toLowerCase()] ?? [], initial[f.attribute.toLowerCase()] ?? [])),
    [form, values, initial],
  );
  // Asking before unsaved values are left needs the application's router; a form on its own has nowhere to go.
  const routed = useInRouterContext();

  const submit = (e: FormEvent) => {
    e.preventDefault();
    setTouched(true);
    // Only send what changed on update so untouched legacy values are never rewritten.
    const payload: Values = {};
    const expected: Values = {};
    for (const f of form.fields) {
      if (!isFieldWritable(form, f, mode)) continue;
      const key = f.attribute.toLowerCase();
      const v = normalizeValues(values[key]);
      if (mode === 'create' || !sameValues(v, initial[key] ?? [])) {
        payload[key] = v;
        expected[key] = initial[key] ?? [];
      }
    }
    const { errors: errs } = validateFormValues(form, payload, { mode });
    setClientErrors(errs);
    if (Object.keys(errs).length) return;
    onSubmit(payload, mode === 'create' ? undefined : expected);
  };

  const groups = groupBySection(visible);
  const topError = error && !(error instanceof ApiError && error.details && Object.keys(error.details).length && error.status === 400);

  return (
    <form className="entry-form" onSubmit={submit} noValidate>
      {!preview && routed && <UnsavedGuard dirty={dirty} />}
      {header}
      {changedElsewhere && (
        <Alert tone="warning" title="This entry changed since you opened it">
          Saving sends only the fields you changed.{' '}
          <button
            type="button"
            className="link-btn"
            onClick={() => {
              setInitial(latest);
              setValues(latest);
            }}
          >
            Discard my changes and load the current entry
          </button>
        </Alert>
      )}
      {topError ? (
        <Alert tone="danger">{(error as Error).message}</Alert>
      ) : touched && Object.keys(errors).length > 0 ? (
        <Alert tone="danger">Please correct the highlighted fields.</Alert>
      ) : null}
      {groups.map((g) => (
        <fieldset key={g.section || '_'} className="form-section">
          {g.section && <legend>{g.section}</legend>}
          <div className="form-grid">
            {g.fields.map((f) => {
              const key = f.attribute.toLowerCase();
              const writable = isFieldWritable(form, f, mode);
              return (
                <div key={f.id} className={f.widget === 'textarea' || f.multiValued ? 'span-2' : undefined}>
                  <ConnectedField
                    definitionId={definitionId}
                    field={f}
                    values={values[key] ?? []}
                    disabled={!writable || !!submitting}
                    editable={writable}
                    error={errors[key]}
                    onChange={(v) => {
                      setValues((s) => ({ ...s, [key]: v }));
                      if (clientErrors[key]) setClientErrors(({ [key]: _, ...rest }) => rest);
                    }}
                  />
                </div>
              );
            })}
          </div>
        </fieldset>
      ))}
      <div className="form-actions">
        {onCancel && (
          <Button onClick={onCancel} disabled={submitting}>
            Cancel
          </Button>
        )}
        <Button type="submit" variant="primary" loading={submitting} disabled={mode !== 'create' && !dirty}>
          {submitLabel ?? (mode === 'create' ? 'Create' : 'Save changes')}
        </Button>
      </div>
    </form>
  );
}
