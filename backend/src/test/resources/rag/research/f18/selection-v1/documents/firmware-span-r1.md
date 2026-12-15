# Span D6 Pro R1 firmware bulletin — display modes

## Scope and identification
This bulletin applies only to Span D6 Pro units marked hardware revision R1. The revision is printed on the underside label; the application version is not the hardware revision. The standard Span D6, D6 Pro R2 and Span D12 are excluded. Read the firmware version in the Span Utility under Device > Information before applying the restrictions below.

## Version-specific behavior
On Span D6 Pro R1 with firmware earlier than 1.4.0, independent dual-display mode is limited to two 1080p 30 Hz screens. On Span D6 Pro R1 with firmware 1.4.0 or later, two independent 1080p 60 Hz displays are supported when the host supports MST and the dock has a suitable PD supply. The product page's normal display limits apply after the update; other power and host requirements are unchanged. A single-display configuration is not affected by this bulletin.

## Update procedure
Use Span Utility > Device > Firmware and choose the package identified as SD6-P-R1. Disconnect external storage before the update and keep the dock connected to a stable compatible power supply. Do not interrupt the update or use an image intended for R2. After the utility reports completion, reconnect one display and then test the second. If the utility cannot recognize the R1 unit, contact service rather than repeatedly applying a different package. This bulletin does not describe any rollback procedure.
