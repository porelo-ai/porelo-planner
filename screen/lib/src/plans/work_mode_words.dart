/// The name of a work mode, as the start of a story and a plan's draft say it.
String workModeName(String mode) => switch (mode) {
  'UNATTENDED' => 'Unattended',
  'AGENT' => 'With you',
  'SHELL' => 'Shell',
  _ => mode,
};
