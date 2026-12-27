A programmer says an acceptance test is wrong. You are independent of both. The brief is the authority; contracts refine it and must not contradict it.

# Brief
$brief

# Contracts
$contracts

# Test file
```python
$source
```

# Disputed case
$name

# Its failure
$detail

# The programmer's reason
$reason

Rule `test_wrong` only if this case demands something that contradicts the brief, or demands something neither the brief nor the contracts require (or its expected value is miscalculated). Otherwise rule `code_wrong`. Being hard to pass is not a reason. Give the reason in one or two sentences.
