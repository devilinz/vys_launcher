# Deploy do anl-backend — Oracle Always Free (permanente e grátis)

Arquitetura final:

```
  Launcher (PC do jogador)
     │  1) POST /session (convite)         ┌───────────────────────────┐
     │  2) GET  /key                ─────▶ │  anl-backend (VM Oracle)  │  nunca dorme
     │                                     │  Java 21, porta 8080       │
     │  3) baixa o blob  ───────────────▶  GitHub Releases (.anlpack)   │  CDN grátis
     │  4) abre o Minecraft com a chave    └───────────────────────────┘
```

O blob de 30 MB fica no **GitHub Releases** (não pesa no backend). O backend só faz
autenticação (texto pequeno) e entrega a chave. Tudo grátis e permanente.

---

## Fase A — Blob no GitHub Releases

1. Crie (ou use) um repositório no GitHub. Pode ser **privado** — o asset do Release
   ainda é baixável pelo link direto; de qualquer forma o blob é criptografado.
2. Vá em **Releases → Draft a new release**, tag `v1`.
3. Em **Attach binaries**, suba o arquivo:
   `anl-backend/deploy/anl-blob.anlpack`
4. Publique. Clique com o botão direito no asset → **Copiar endereço do link**.
   Fica tipo: `https://github.com/SEU_USUARIO/SEU_REPO/releases/download/v1/anl-blob.anlpack`
5. Esse link vai em `ANL_BLOB_URL` (Fase C). O `ANL_BLOB_SHA256` já está calculado no
   `anl-backend.env.example`. **Se trocar o blob, o SHA muda** — me avise que recalculo.

---

## Fase B — Criar a VM Always Free

1. Crie a conta em https://www.oracle.com/cloud/free/ (precisa de cartão para
   verificação; **recursos Always Free não são cobrados**). Escolha a região mais perto
   (ex.: **Brazil East (São Paulo)**).
2. No console: **Compute → Instances → Create instance**.
   - **Image:** Canonical Ubuntu 22.04 (ou 24.04).
   - **Shape:** marque **Always Free eligible**. Pegue `VM.Standard.A1.Flex` (ARM) com
     **1 OCPU / 6 GB** (sobra), ou se não houver ARM, o `VM.Standard.E2.1.Micro` (AMD).
   - **SSH keys:** deixe o console **gerar um par** e **baixe a chave privada**
     (`.key`) — você vai usar pra entrar. Guarde bem.
   - Crie. Anote o **Public IP address** da instância.
3. **Abrir a porta 8080 (camada de rede):** menu da instância → clique na **Subnet** →
   **Security List** (default) → **Add Ingress Rules**:
   - Source CIDR `0.0.0.0/0`, IP Protocol `TCP`, Destination Port Range `8080`. Salvar.
   *(Para HTTPS depois, abra também 80 e 443.)*

---

## Fase C — Instalar o backend na VM

1. **Entrar por SSH** (do seu PC, no PowerShell, na pasta onde está a chave baixada):
   ```powershell
   ssh -i caminho\para\sua-chave.key ubuntu@SEU_IP_PUBLICO
   ```
2. **Preparar o env:** copie `anl-backend.env.example` para `anl-backend.env`, e preencha:
   - `ANL_AES_KEY` = a chave que te passei no chat.
   - `ANL_BLOB_URL` = o link do Release (Fase A).
   - (o `ANL_BLOB_SHA256` já vem preenchido para o blob atual).
3. **Enviar os arquivos** para a VM (do seu PC, noutra janela PowerShell). A partir de
   `anl-backend/`:
   ```powershell
   scp -i sua-chave.key build\anl-backend.jar deploy\anl-backend.env deploy\anl-backend.service invite-codes.json deploy\setup-oracle.sh ubuntu@SEU_IP:~/
   ```
4. **Na sessão SSH, rodar o setup** (instala Java 21, cria o serviço, abre o firewall local):
   ```bash
   bash setup-oracle.sh
   ```
   No fim ele faz um `/health`. Se responder, o backend está no ar.
5. **Testar de fora** (do seu PC):
   `http://SEU_IP:8080/health` no navegador → deve responder OK.

---

## Fase D — Apontar o launcher e testar

No `anl-launcher.properties` (ao lado do `ANL Launcher.exe`):
```
backend.url=http://SEU_IP:8080
mc.server=sp-22.magnohost.com.br:25584
```
Abra o launcher, use um convite válido (ex.: `INVITE-EXEMPLO-0001`) + seu nome, e clique JOGAR.

> Pré-requisito do jogador (por enquanto): ter **Minecraft 1.21.1 + Fabric** instalados.

---

## Fase E — HTTPS (antes de abrir pros jogadores de verdade)

HTTP puro expõe a chave na rede. Para HTTPS grátis e permanente:
1. Crie um subdomínio grátis no **DuckDNS** (ex.: `anl-seuNome.duckdns.org`) apontando
   para o IP da VM.
2. Abra as portas 80 e 443 (Security List + firewall local).
3. Instale o **Caddy** (reverse proxy com HTTPS automático via Let's Encrypt):
   ```bash
   sudo apt install -y debian-keyring debian-archive-keyring apt-transport-https curl
   curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | sudo gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
   curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | sudo tee /etc/apt/sources.list.d/caddy-stable.list
   sudo apt update && sudo apt install -y caddy
   ```
   `/etc/caddy/Caddyfile`:
   ```
   anl-seuNome.duckdns.org {
       reverse_proxy localhost:8080
   }
   ```
   `sudo systemctl restart caddy`
4. Troque o launcher para `backend.url=https://anl-seuNome.duckdns.org` (sem porta).

Me chame quando chegar aqui que eu te acompanho.

---

## Gerenciar convites

`/opt/anl/invite-codes.json` — um objeto por jogador:
```json
{ "code": "INVITE-FULANO-01", "label": "Fulano", "active": true, "maxUses": 1, "uses": 0 }
```
Após editar: `sudo systemctl restart anl-backend`. (Posso te fazer um comandinho que gera
códigos aleatórios, se preferir não editar na mão.)

### Comandos úteis
- Logs ao vivo: `journalctl -u anl-backend -f`
- Reiniciar: `sudo systemctl restart anl-backend`
- Status: `systemctl status anl-backend`
