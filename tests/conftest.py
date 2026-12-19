import numpy as np
import pytest

from ambience_dsp.core import FrequencyGrid
from ambience_dsp.measurement import LogSweep
from ambience_dsp.sim import SimulatedRoom

FS = 48000


@pytest.fixture(scope="session")
def sweep():
    return LogSweep(duration_s=3.0, fs=FS, post_silence_s=1.5)


@pytest.fixture(scope="session")
def room():
    return SimulatedRoom(fs=FS)


@pytest.fixture(scope="session")
def freqs():
    return FrequencyGrid(20, 20000, 48).freqs()
