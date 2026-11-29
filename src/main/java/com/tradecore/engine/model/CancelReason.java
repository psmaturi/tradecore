package com.tradecore.engine.model;

public enum CancelReason {
    /** The client asked for it. */
    REQUESTED,
    /** IOC remainder that could not be filled immediately. */
    IOC_REMAINDER,
    /** FOK order that could not be filled in full. */
    FOK_NOT_FILLABLE,
    /** Market order remainder: no more liquidity on the other side. */
    NO_LIQUIDITY
}
