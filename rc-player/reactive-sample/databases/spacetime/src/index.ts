import { schema, table, t } from 'spacetimedb/server';

// A conference's live sessions, and the designs that draw them: both are rows.
const db = schema({
  session: table(
    { public: true },
    {
      id: t.u32().primaryKey(),
      title: t.string(),
      room: t.string(),
      votes: t.u32(),
      live: t.bool(),
    }
  ),
  design: table(
    { public: true },
    { name: t.string().primaryKey(), document: t.string() } // base64 .rc
  ),
});
export default db;

export const reset = db.reducer({ count: t.u32() }, (ctx, { count }) => {
  for (const s of [...ctx.db.session.iter()]) ctx.db.session.id.delete(s.id);
  for (let id = 0; id < count; id++)
    ctx.db.session.insert({ id, title: `Session ${id}`, room: `Room ${id % 4}`, votes: 0, live: id === 0 });
});
export const addSession = db.reducer({ id: t.u32(), title: t.string() }, (ctx, { id, title }) => {
  ctx.db.session.insert({ id, title, room: 'Room 9', votes: 0, live: false });
});
export const vote = db.reducer({ id: t.u32() }, (ctx, { id }) => {
  const s = ctx.db.session.id.find(id);
  if (s) ctx.db.session.id.update({ ...s, votes: s.votes + 1 });
});
export const setLive = db.reducer({ id: t.u32(), live: t.bool() }, (ctx, { id, live }) => {
  const s = ctx.db.session.id.find(id);
  if (s) ctx.db.session.id.update({ ...s, live });
});
export const publishDesign = db.reducer({ name: t.string(), document: t.string() }, (ctx, row) => {
  if (ctx.db.design.name.find(row.name)) ctx.db.design.name.update(row);
  else ctx.db.design.insert(row);
});
