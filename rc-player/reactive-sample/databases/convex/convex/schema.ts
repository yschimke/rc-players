import { defineSchema, defineTable } from "convex/server";
import { v } from "convex/values";
export default defineSchema({
  session: defineTable({ key: v.number(), title: v.string(), room: v.string(), votes: v.number(), live: v.boolean() }).index("key", ["key"]),
});
