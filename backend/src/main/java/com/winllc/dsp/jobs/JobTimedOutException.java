package com.winllc.dsp.jobs;

/** Thrown inside a job that has run past its time limit, at its next checkpoint; the job fails with this message. */
public class JobTimedOutException extends RuntimeException {
  public JobTimedOutException(String message) {
    super(message, null, false, false);
  }
}
