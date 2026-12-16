# New Oracle Always Free VM for Call Recorder (checklist)

1. **Region**: pick your home region at sign-up (e.g. India West (Mumbai) / India South (Hyderabad)). It can't change
   later and Always Free A1 capacity is per region.
2. **Create instance** (Compute › Instances › Create):
   - Image: **Canonical Ubuntu 24.04** (aarch64).
   - Shape: **Ampere › VM.Standard.A1.Flex, 4 OCPU, 24 GB RAM** (the whole Always Free A1 allowance).
     If it says "Out of capacity", retry later or try another availability domain; 2 OCPU / 12 GB also works.
   - Networking: create new VCN + **public subnet**, **Assign a public IPv4 address: yes**.
   - SSH keys: **Upload public key** (your laptop's `~/.ssh/id_ed25519.pub`; create one with
     `ssh-keygen -t ed25519` if you have none). Keep the private key safe; Oracle can't recover it.
   - Boot volume: 100 GB is fine (Always Free total is 200 GB).
3. **Reserve the IP** (Networking › IP management › Reserved public IPs › Reserve, then on the instance's VNIC ›
   IPv4 addresses › edit › *Reserved public IP*). Otherwise the IP can change after a stop/start.
4. **Security list** (VCN › Security Lists › Default › Add Ingress Rules), source `0.0.0.0/0`:
   TCP **80**, TCP **443**, UDP **443** (HTTP/3). Keep TCP 22 (SSH); ideally limit it to your own IP.
5. **DNS**: in the Free Domain panel set `callrecorder.work.gd` **A** → the reserved IP. Check:
   `nslookup callrecorder.work.gd` prints it.
6. **Install** from your laptop:
   ```
   scp install.sh ubuntu@<IP>:~
   ssh ubuntu@<IP>
   bash install.sh
   ```
   It installs Docker, opens 80/443 in the VM firewall, adds swap and automatic security updates, asks you to add
   a read-only deploy key on GitHub, asks for the web password, prints the master key + phone token (save both),
   builds and starts everything with its own HTTPS (Caddy / Let's Encrypt), and installs auto-deploy.
7. **Phone**: Call Recorder app › Vault › paste the token.

Avoid idle reclamation: Oracle may reclaim Always Free instances whose CPU stays under ~20% for 7 days. Upgrading
the account to Pay As You Go (still $0 for Always Free resources) exempts it.
