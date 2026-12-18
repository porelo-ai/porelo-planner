import 'package:flutter/material.dart';

import '../shared/hooks.dart';
import 'planning_board.dart';
import '../shared/ui/style.dart';

/// The offer, while a board's planner says its Porelo-Vault is locked, to have the window open that vault; shown only
/// when the window can, by `PlanningVaultUnlock`. The planner notices the unlock by itself and reads the board again,
/// so the offer asks it nothing.
class VaultUnlockOffer extends StatefulWidget {
  /// Offers for [board] through [host], naming [provider], the machine supplying the board.
  const VaultUnlockOffer({required this.board, required this.host, required this.provider, super.key});

  /// The board whose planner said its vault is locked.
  final PlanningBoard board;

  /// The window; it offers only when it is a [PlanningVaultUnlock].
  final PlanningHost host;

  /// The name of the machine whose planner said its vault is locked.
  final String provider;

  /// Whether [board]'s planner says its vault is locked: by the board it answered, or by refusing a call.
  static bool locked(PlanningBoard board) =>
      board.snapshot?.vaultLocked == true || board.refusal?.name == 'VaultLocked';

  @override
  State<VaultUnlockOffer> createState() => _VaultUnlockOfferState();
}

class _VaultUnlockOfferState extends State<VaultUnlockOffer> {
  bool _calling = false;
  bool _opened = false;
  String? _failed;

  /// Counts the calls, so an answer to one left behind changes nothing.
  int _call = 0;

  @override
  void didUpdateWidget(VaultUnlockOffer old) {
    super.didUpdateWidget(old);
    if (!identical(old.board, widget.board)) {
      _call++;
      _calling = false;
      _opened = false;
      _failed = null;
    }
  }

  Future<void> _unlock(PlanningVaultUnlock vault) async {
    final call = ++_call;
    setState(() {
      _calling = true;
      _failed = null;
    });
    var opened = false;
    try {
      opened = await vault.unlockVault(provider: widget.provider);
    } catch (error) {
      if (mounted && call == _call) setState(() => _failed = planningFailureWords(error));
    } finally {
      if (mounted && call == _call) {
        setState(() {
          _calling = false;
          _opened = opened;
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: widget.board,
    builder: (context, _) {
      final host = widget.host;
      if (!VaultUnlockOffer.locked(widget.board)) {
        // Open again: a later lock offers the unlock anew.
        _opened = false;
        _failed = null;
        return const SizedBox.shrink();
      }
      if (host is! PlanningVaultUnlock || widget.provider.isEmpty) return const SizedBox.shrink();
      final vault = host as PlanningVaultUnlock;
      return Padding(
        padding: const EdgeInsets.symmetric(vertical: Space.small),
        child: Wrap(
          spacing: Space.normal,
          runSpacing: Space.small,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            Text('The Porelo-Vault on ${widget.provider} is locked; this is the board last read.'),
            if (_opened)
              const Text('The vault is open; the planner reads the board again.', key: Key('vault-unlock-opened'))
            else
              FilledButton.tonal(
                key: const Key('vault-unlock-offer'),
                onPressed: _calling ? null : () => _unlock(vault),
                child: const Text('Unlock'),
              ),
            if (_failed case final failed?) Text(failed, key: const Key('vault-unlock-failed')),
          ],
        ),
      );
    },
  );
}
