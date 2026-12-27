Fix a program that fails some acceptance tests.

# Brief
$brief

# Contracts (binding)
$contracts

# What you may change
$owns
Everything else is thrown away. $others

Build command (from /work): `$build`
Run command: `$run` with `ROOT=/work`
The acceptance tests are in tests/acceptance/ (read-only). Run one with `python3 tests/acceptance/ct_harness.py "case name"`, all with `python3 tests/acceptance/ct_harness.py` (set nothing else; `CT_RUN` and `ROOT` are already exported below).
Before running them: `export ROOT=/work CT_RUN=$run_quoted`

# Failing cases
$failures

Find the cause and fix the program, not the tests. Fix it in general; never special-case a test's inputs. Keep the other cases passing. If a test contradicts the brief or a contract, expects a miscalculated value, or is broken in its own code, call `dispute_test` with its name and why, and do not bend the program to it.
$feedback
