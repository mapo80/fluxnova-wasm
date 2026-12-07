# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""``python -m fluxnova_wasm`` is the ``fluxnova`` command."""

import sys

from .cli import main

sys.exit(main())
