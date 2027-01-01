// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

/**
 * Thrown when a script attempts to register an event listener for an event type disallowed by
 * {@code permissions[...]} in {@code config.txt}.
 */
public class EventAccessDeniedException extends RuntimeException {
  private final String eventName;
  private final String scriptName;
  private final String policyLabel;

  public EventAccessDeniedException(String eventName, String scriptName, String policyLabel) {
    super(buildMessage(eventName, scriptName, policyLabel));
    this.eventName = eventName;
    this.scriptName = scriptName;
    this.policyLabel = policyLabel;
  }

  public EventAccessDeniedException(
      String eventName, String scriptName, String policyLabel, String message) {
    super(message);
    this.eventName = eventName;
    this.scriptName = scriptName;
    this.policyLabel = policyLabel;
  }

  public String eventName() {
    return eventName;
  }

  public String scriptName() {
    return scriptName;
  }

  public String policyLabel() {
    return policyLabel;
  }

  private static String buildMessage(String eventName, String scriptName, String policyLabel) {
    return "Event access denied: event '%s' is not allowed for script '%s' (%s)"
        .formatted(eventName, scriptName, policyLabel);
  }
}
