import type { EntryAttributes, FormDefinition, FormField, OptionItem } from '@dsp/shared';
import { getAttr } from '@dsp/shared';
import { useOptionLabels } from '../api/hooks';
import { optionLabel } from './FieldInput';
import { groupBySection } from './EntryForm';

/**
 * One field's values, as labels for a drop down. A directory-search drop down's labels are
 * fetched here unless `labels` brings them (a list page fetches them once for all its rows).
 */
export function FieldValue({
  field,
  values,
  definitionId,
  labels,
}: {
  field: FormField;
  values: string[];
  definitionId: string;
  labels?: { options: OptionItem[] | undefined };
}) {
  const isLdap = field.widget === 'dropdown' && field.dropdown?.type === 'ldap';
  const q = useOptionLabels(definitionId, field.id, values, isLdap && !labels);
  const options = field.dropdown?.type === 'static' ? field.dropdown.options : (labels ? labels.options : q.data?.options);
  if (!values.length) return <span className="muted">—</span>;

  const render = (v: string) => {
    const label = optionLabel(options, v, field);
    // Encoded: the value comes from the directory, and "a@b.c?cc=…&body=…" written as it is made a
    // link that also filled in other recipients and a text (P2-FEC-16). "@" stays, as an address has it.
    if (field.format === 'email') return <a href={`mailto:${encodeURIComponent(v).replace(/%40/g, '@')}`}>{v}</a>;
    if (field.format === 'phone') return <a href={`tel:${v.replace(/[^\d+]/g, '')}`}>{v}</a>;
    if (field.format === 'url' && /^https?:\/\//i.test(v)) {
      return (
        <a href={v} target="_blank" rel="noreferrer noopener">
          {v}
        </a>
      );
    }
    if (field.widget === 'dropdown' && field.multiValued) return <span className="chip chip-static" title={v}>{label}</span>;
    return <span title={label !== v ? v : undefined}>{label}</span>;
  };

  if (field.widget === 'textarea') {
    return (
      <div className="value-text">
        {values.map((v, i) => (
          <p key={i}>{v}</p>
        ))}
      </div>
    );
  }
  return (
    <div className={field.widget === 'dropdown' && field.multiValued ? 'chips' : 'value-list'}>
      {values.map((v) => (
        <span key={v}>{render(v)}</span>
      ))}
    </div>
  );
}

export function EntryDetails({ form, attributes, definitionId, hideEmpty }: { form: FormDefinition; attributes: EntryAttributes; definitionId: string; hideEmpty?: boolean }) {
  const fields = hideEmpty ? form.fields.filter((f) => getAttr(attributes, f.attribute).length) : form.fields;
  return (
    <div className="entry-details">
      {groupBySection(fields).map((g) => (
        <section key={g.section || '_'} className="detail-section">
          {g.section && <h3>{g.section}</h3>}
          <dl className="detail-grid">
            {g.fields.map((f) => (
              <div key={f.id} className={f.widget === 'textarea' ? 'span-2' : undefined}>
                <dt>{f.label}</dt>
                <dd>
                  <FieldValue field={f} values={getAttr(attributes, f.attribute)} definitionId={definitionId} />
                </dd>
              </div>
            ))}
          </dl>
        </section>
      ))}
    </div>
  );
}
