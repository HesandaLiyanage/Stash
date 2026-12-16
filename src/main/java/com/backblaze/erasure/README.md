# Backblaze JavaReedSolomon (copied, unchanged)

Source: https://github.com/Backblaze/JavaReedSolomon at commit
`d3c481dc69471e0c47ff6f67f33d53bde941675e` (MIT, see `LICENSE` in this folder).

The library is not published to Maven Central, so its source files are copied here byte for byte
(every file's git blob hash matches the upstream tree). Do not edit them: Stash only calls
`ReedSolomon.create`, `encodeParity` and `decodeMissing` through `dev.stash.erasure.ErasureCodec`.

All 12 coding loops are kept because `CodingLoop.ALL_CODING_LOOPS` names them; only
`InputOutputByteTableCodingLoop` (the default of `ReedSolomon.create`) is used.
