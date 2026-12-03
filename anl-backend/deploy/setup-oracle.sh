#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
#  ANL backend — one-shot setup on an Oracle Always Free Ubuntu VM.
#  Run AFTER you have uploaded these files into your home dir on the VM:
#     anl-backend.jar   anl-backend.env   invite-codes.json
#  Usage:   bash setup-oracle.sh
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail
PORT="${ANL_PORT:-8080}"

echo "==> Installing Java 21 (headless)..."
sudo apt-get update -y
sudo apt-get install -y openjdk-21-jre-headless

echo "==> Creating service user + /opt/anl ..."
sudo useradd --system --no-create-home --shell /usr/sbin/nologin anl 2>/dev/null || true
sudo mkdir -p /opt/anl

echo "==> Installing files into /opt/anl ..."
for f in anl-backend.jar anl-backend.env invite-codes.json anl-backend.service; do
  if [ ! -f "$HOME/$f" ]; then echo "MISSING: ~/$f (upload it first)"; exit 1; fi
done
sudo cp "$HOME/anl-backend.jar" "$HOME/anl-backend.env" "$HOME/invite-codes.json" /opt/anl/
sudo cp "$HOME/anl-backend.service" /etc/systemd/system/anl-backend.service
sudo chown -R anl:anl /opt/anl
sudo chmod 600 /opt/anl/anl-backend.env   # key file: owner-only

echo "==> Opening firewall for TCP ${PORT} (Oracle Ubuntu uses iptables) ..."
sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport "${PORT}" -j ACCEPT || true
if command -v netfilter-persistent >/dev/null 2>&1; then
  sudo netfilter-persistent save || true
else
  sudo apt-get install -y iptables-persistent && sudo netfilter-persistent save || true
fi

echo "==> Starting the service ..."
sudo systemctl daemon-reload
sudo systemctl enable --now anl-backend

sleep 2
echo "==> Health check:"
curl -fsS "http://localhost:${PORT}/health" && echo || echo "(health not OK yet — check: journalctl -u anl-backend -e)"
echo
echo "DONE. Remember to ALSO add an Ingress rule for TCP ${PORT} in the Oracle"
echo "console (VCN > Security List), or external clients still cannot reach it."
echo "Logs:    journalctl -u anl-backend -f"
echo "Restart: sudo systemctl restart anl-backend"
