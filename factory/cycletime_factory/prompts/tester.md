Write black-box acceptance tests for the program described below. You will never see its code. Other people build it from the same brief and contracts, and they cannot change your tests.

# Brief
$brief

# Contracts
$contracts

# Test files
Return Python 3 files named `test_something.py`. Use only the standard library and this harness:

```python
$harness_doc
```

`run(*args, stdin="", env=None, timeout=10)` returns `.code`, `.stdout`, `.stderr`. `start(*args)` returns a `subprocess.Popen` for long-running programs. Each case runs in its own empty directory, so it may create files there with relative paths and pass them as arguments.

# Rules
- One `@case` per behaviour, with a descriptive unique name. Cover every requirement in the brief: normal use, edge cases, and errors.
- Assert only what the brief or a contract states. Do not invent wording, ordering or formats that they leave open.
- Work out expected values carefully by hand; a wrong expectation wastes everyone's money.
- Cases are independent of each other. Run the program only through `run()` and `start()`; never name its path or files.
- Always put the result in the assert message (`assert r.code == 0, r`).
- Usually 15 to 40 cases.
$errors
