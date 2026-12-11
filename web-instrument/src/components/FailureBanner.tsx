/**
 * FailureBanner.tsx - States what happened to the bike, then offers the next step.
 */

import { Alert, Button, CloseButton, Link } from "@heroui/react";
import type { InstrumentState } from "../types.ts";
import type { SessionController } from "../core/sessionController.ts";
import { describeFailure, RECOVERY_URL, REPO_MORE_OPTIONS_URL } from "../domain/errors.ts";

interface FailureBannerProps {
  state: InstrumentState;
  controller: SessionController;
  onShowDiagnostics?: () => void;
}

export function FailureBanner({ state, controller, onShowDiagnostics }: FailureBannerProps) {
  const connected = Boolean(state.identity);
  const busy = state.phase !== "ready";
  if (!state.failure) {
    // Dismissing the failure must not hide the way back: until a reconnect,
    // saves are refused, and Disconnect would discard the staged edits.
    if (!state.linkLost || !connected) return null;
    return (
      <Alert status="warning" data-testid="link-lost-banner">
        <Alert.Indicator />
        <Alert.Content className="min-w-0">
          <Alert.Title>Link closed</Alert.Title>
          <Alert.Description>Reconnect to read the bike’s current settings before saving. Staged changes are kept when the same component answers.</Alert.Description>
          <div className="mt-3 flex flex-wrap gap-2">
            <Button size="sm" isDisabled={busy} onPress={() => controller.reconnect().catch(() => {})} data-testid="btn-link-reconnect">
              Reconnect
            </Button>
          </div>
        </Alert.Content>
      </Alert>
    );
  }
  const failure = describeFailure(state.failure, state.transport, state.schema);
  // A later rejection (e.g. staging an Undo) replaces the failure text, not the lost link.
  const linkLost = failure.linkLost || state.linkLost;

  return (
    <Alert status="danger" data-testid="error-banner">
      <Alert.Indicator />
      <Alert.Content className="min-w-0">
        <Alert.Title>{failure.title}</Alert.Title>
        {failure.outcome && <p className="mt-1 text-sm font-medium" data-testid="error-outcome">{failure.outcome}</p>}
        <Alert.Description className="whitespace-pre-line [overflow-wrap:anywhere]">{failure.message}</Alert.Description>
        <div className="mt-3 flex flex-wrap items-center gap-3">
          {/* Reading or reconnecting would talk to a motor that may be in its bootloader. */}
          {failure.critical ? (
            <Link href={RECOVERY_URL} target="_blank" rel="noreferrer" className="text-sm" data-testid="error-recovery-steps">
              Recovery steps
              <Link.Icon />
            </Link>
          ) : connected && linkLost ? (
            <Button size="sm" isDisabled={busy} onPress={() => controller.reconnect().catch(() => {})} data-testid="btn-error-reconnect">
              Reconnect
            </Button>
          ) : connected && !["connect", "stage"].includes(state.failure.kind) ? (
            <Button size="sm" isDisabled={busy} onPress={() => controller.readAllParameters().catch(() => {})} data-testid="btn-error-read">
              Read settings from bike
            </Button>
          ) : null}
          {onShowDiagnostics && (
            <Button variant="tertiary" size="sm" onPress={onShowDiagnostics}>
              View details
            </Button>
          )}
          {!failure.critical && (
            <Link href={REPO_MORE_OPTIONS_URL} target="_blank" rel="noreferrer" className="text-xs" data-testid="error-repo-link">
              More options on GitHub
              <Link.Icon />
            </Link>
          )}
        </div>
      </Alert.Content>
      <CloseButton aria-label="Dismiss error" onPress={() => controller.dismissError()} />
    </Alert>
  );
}
