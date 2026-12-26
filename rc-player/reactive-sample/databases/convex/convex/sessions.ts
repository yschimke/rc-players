import { mutation, query } from "./_generated/server";
import { v } from "convex/values";
export const list = query({ args: {}, handler: async (ctx) =>
  (await ctx.db.query("session").withIndex("key").collect()).map(({ key, title, room, votes, live }) => ({ id: key, title, room, votes, live })) });
export const reset = mutation({ args: { count: v.number() }, handler: async (ctx, { count }) => {
  for (const s of await ctx.db.query("session").collect()) await ctx.db.delete(s._id);
  for (let id = 0; id < count; id++) await ctx.db.insert("session", { key: id, title: `Session ${id}`, room: `Room ${id % 4}`, votes: 0, live: id === 0 });
} });
export const addSession = mutation({ args: { id: v.number(), title: v.string() }, handler: async (ctx, { id, title }) => {
  await ctx.db.insert("session", { key: id, title, room: "Room 9", votes: 0, live: false }); } });
export const vote = mutation({ args: { id: v.number() }, handler: async (ctx, { id }) => {
  const s = await ctx.db.query("session").withIndex("key", q => q.eq("key", id)).unique();
  if (s) await ctx.db.patch(s._id, { votes: s.votes + 1 }); } });
