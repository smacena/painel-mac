#!/usr/bin/env bash
# Roda com cwd=android/. KVM para o emulador não cair em emulação pura (regra udev padrão dos runners).
# GitHub roda run: com bash -e; preserva a mesma semântica de falha.
set -e
echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' \
  | sudo tee /etc/udev/rules.d/99-kvm4all.rules
sudo udevadm control --reload-rules
sudo udevadm trigger --name-match=kvm
