package com.caf.fmradio;

// Subset of the FM2 service interface in LineageOS 17.1.
// Keep the original transaction IDs when omitting operations.
interface IFMRadioService {
    boolean fmOn() = 0;
    boolean fmOff() = 1;
    boolean isFmOn() = 3;
    boolean tune(int frequency) = 15;
    boolean isAntennaAvailable() = 31;
}
