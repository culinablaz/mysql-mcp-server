// What a connection's settings mean for each database type. No page access here, so
// src/test/js/connection.test.mjs can check it without a browser.

/** The form's two database types; postgresql is the same as postgres, and anything else reads as MySQL. */
export const typeOf = c => /^postgres(ql)?$/i.test(String((c && c.type) || '').trim()) ? 'postgres' : 'mysql';
export const defaultPort = type => type === 'postgres' ? 5432 : 3306;

/**
 * The schemas to save. On MySQL the default database is one of them, so it is added to a list that lacks it. On
 * PostgreSQL the database is no schema, and the first one listed is where names without a schema are looked up: the
 * saved order stays, and in a new list public comes first.
 */
export function schemaList(type, database, picked, saved = []) {
  const all = [...new Set(picked)];
  if (type !== 'postgres') {
    if (database && all.length && !all.includes(database)) all.unshift(database);
    return all;
  }
  const kept = saved.filter(s => all.includes(s));
  const added = all.filter(s => !kept.includes(s));
  if (!kept.length && added.includes('public')) return ['public', ...added.filter(s => s !== 'public')];
  return [...kept, ...added];
}

/** Whether the saved password's address changed: another type, server, tunnel or user. */
export function addressDiffers(saved, form) {
  const text = v => String(v || '').trim();
  if (typeOf(saved) !== typeOf(form) || text(saved.tunnel) !== text(form.tunnel)) return true;
  if ((saved.user || '') !== (form.user || '')) return true;
  if (text(form.tunnel)) return false;
  return text(saved.host).toLowerCase() !== text(form.host).toLowerCase()
    || Number(saved.port || defaultPort(typeOf(saved))) !== Number(form.port || defaultPort(typeOf(form)));
}
