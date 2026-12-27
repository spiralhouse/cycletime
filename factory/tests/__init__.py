import sys
from pathlib import Path

# tests/bench imports its helpers as `support`
sys.path.insert(0, str(Path(__file__).parent / "bench"))
