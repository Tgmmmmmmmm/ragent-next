# Span dock error and display diagnostics

## D-21: host link warning
On Span D6 Pro, D-21 indicates that the host video link failed negotiation. First disconnect the upstream host cable and reconnect it using the supplied VIDEO-20 cable. Test one monitor and verify the host supports DisplayPort Alt Mode. If D-21 persists with a known compatible host and cable, submit the dock revision and firmware version to service. D-21 is not a request to install a firmware image from another model.

## D-22: input power warning
On Span D6 Pro, D-22 indicates that the PD input cannot meet the active display configuration's power requirement. Reduce the setup to a single display, verify the adapter and power cable ratings, then reconnect the second display if the host and dock conditions are satisfied. On Span D12 the power arrangement is different; check the dedicated barrel adapter instead of attaching a USB-C charger to a data port.

## Ethernet without video
A working wired network connection confirms only the data path, not DisplayPort support. Inspect the host's graphics specification and connect the monitor directly if possible. If the host works directly but the dock does not, isolate a single video cable and output. For an early D6 Pro R1 unit, consult the revision notice for the supported firmware range before escalating. Do not discard a functioning cable merely because a mirrored display was mistaken for an independent desktop.
