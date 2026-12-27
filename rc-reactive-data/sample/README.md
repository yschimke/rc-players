# Reactive data sample

A list of sessions people vote on, over [SpacetimeDB](https://spacetimedb.com). The design is
[`RC_REACTIVE_DATA.md`](../../docs/design/RC_REACTIVE_DATA.md).

`ReactiveTest` runs in every build, with a database in memory. The other two need asking for:

```sh
# With SpacetimeDB 2.19 installed, in two terminals:
spacetime start --listen-addr 127.0.0.1:3111
cd rc-reactive-data/sample/database && npm install &&
  spacetime publish live-votes --server http://127.0.0.1:3111 --anonymous

./gradlew :rc-reactive-data-sample:test --tests '*SpacetimeTest*' \
  -Prc.reactive.spacetime=ws://127.0.0.1:3111

# Prints to /tmp/measure.txt; add the property above for the database's part.
./gradlew :rc-reactive-data-sample:test --tests '*MeasureTest*' -Prc.reactive.measure=1
```

SpacetimeDB publishes a TypeScript reducer in snake case: `setOpen` is called as `set_open`.
