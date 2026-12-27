import { schema, table, t, SenderError } from 'spacetimedb/server';

const db = schema({
  session: table(
    { public: true },
    { id: t.u32().primaryKey(), title: t.string(), votes: t.u32(), open: t.bool() }
  ),
});
export default db;

export const reset = db.reducer({ count: t.u32() }, (ctx, { count }) => {
  for (const s of [...ctx.db.session.iter()]) ctx.db.session.id.delete(s.id);
  for (let id = 0; id < count; id++)
    ctx.db.session.insert({ id, title: `Session ${id}`, votes: 0, open: true });
});
export const vote = db.reducer({ id: t.u32() }, (ctx, { id }) => {
  const s = ctx.db.session.id.find(id);
  if (!s) throw new SenderError('There is no such session');
  if (!s.open) throw new SenderError('Voting is closed');
  ctx.db.session.id.update({ ...s, votes: s.votes + 1 });
});
export const setOpen = db.reducer({ id: t.u32(), open: t.bool() }, (ctx, { id, open }) => {
  const s = ctx.db.session.id.find(id);
  if (s) ctx.db.session.id.update({ ...s, open });
});
export const add = db.reducer({ id: t.u32(), title: t.string() }, (ctx, { id, title }) => {
  ctx.db.session.insert({ id, title, votes: 0, open: true });
});
export const remove = db.reducer({ id: t.u32() }, (ctx, { id }) => {
  ctx.db.session.id.delete(id);
});
