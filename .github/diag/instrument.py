p = 'Sources/RcNativePlayerCore/NativeSwiftDocumentSession+Tree.swift'
s = open(p).read()
anchor = '    timeSeconds: TimeInterval, visibilityOverride: Int? = nil, stateBranchActive: Int? = nil\n  ) throws -> NativeSwiftNodeSnapshot {\n'
assert s.count(anchor) == 1
s = s.replace(anchor, anchor + '    var diagMarker = 0\n    withUnsafeMutablePointer(to: &diagMarker) { diagLowestStack = min(diagLowestStack, UInt(bitPattern: $0)) }\n')
s += '\nnonisolated(unsafe) var diagLowestStack: UInt = .max\n'
open(p, 'w').write(s)
