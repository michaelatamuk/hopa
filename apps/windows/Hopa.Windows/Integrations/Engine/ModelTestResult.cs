namespace Hopa.Windows.Integrations.Engine;

/// <summary>One short completion: whether the configured provider answers.</summary>
public sealed record ModelTestResult(bool Ok, string Text, string? Error, long Millis);
