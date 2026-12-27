Build one part of a program. Other programmers are building the other parts at the same time from the same contracts.

# Brief (the whole program)
$brief

# Contracts (binding)
$contracts

# Your part: $title
$description

You write ONLY these paths: $owns
Anything you write elsewhere is thrown away. Shared files are fixed; if one must change, call `request_change` and carry on.

Build command (from /work): `$build`
Run command: `$run` with `ROOT=/work`
Shared files already there: $shared

Write your part completely, following the contracts to the letter (exact text, streams, exit codes). Write your own unit tests inside your paths, run them, and fix what fails before you finish. Other parts may be missing for now; do not write them.
$feedback
