// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.
package org.apache.cloudstack.hypervisor.proxmox.resource;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.cloudstack.hypervisor.proxmox.client.ProxmoxApiClient;
import org.apache.cloudstack.hypervisor.proxmox.client.ProxmoxApiException;
import org.apache.cloudstack.hypervisor.proxmox.ssh.ProxmoxSshException;
import org.apache.cloudstack.storage.command.AttachAnswer;
import org.apache.cloudstack.storage.command.AttachCommand;
import org.apache.cloudstack.storage.command.CopyCmdAnswer;
import org.apache.cloudstack.storage.command.CopyCommand;
import org.apache.cloudstack.storage.command.CreateObjectAnswer;
import org.apache.cloudstack.storage.command.CreateObjectCommand;
import org.apache.cloudstack.storage.command.DeleteCommand;
import org.apache.cloudstack.storage.command.DettachAnswer;
import org.apache.cloudstack.storage.command.DettachCommand;
import org.apache.cloudstack.storage.to.PrimaryDataStoreTO;
import org.apache.cloudstack.storage.to.TemplateObjectTO;
import org.apache.cloudstack.storage.to.VolumeObjectTO;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.cloud.agent.api.Answer;
import com.cloud.agent.api.CheckVirtualMachineAnswer;
import com.cloud.agent.api.CheckVirtualMachineCommand;
import com.cloud.agent.api.GetVmWebsocketConsoleAnswer;
import com.cloud.agent.api.GetVolumeStatsAnswer;
import com.cloud.agent.api.GetVolumeStatsCommand;
import com.cloud.agent.api.GetVmWebsocketConsoleCommand;
import com.cloud.agent.api.MigrateAnswer;
import com.cloud.agent.api.MigrateCommand;
import com.cloud.agent.api.PrepareForMigrationAnswer;
import com.cloud.agent.api.PrepareForMigrationCommand;
import com.cloud.agent.api.RebootAnswer;
import com.cloud.agent.api.RebootCommand;
import com.cloud.agent.api.PlugNicAnswer;
import com.cloud.agent.api.PlugNicCommand;
import com.cloud.agent.api.UnPlugNicAnswer;
import com.cloud.agent.api.UnPlugNicCommand;
import com.cloud.agent.api.StartAnswer;
import com.cloud.agent.api.StartCommand;
import com.cloud.agent.api.StopAnswer;
import com.cloud.agent.api.StopCommand;
import com.cloud.agent.api.VolumeStatsEntry;
import com.cloud.agent.api.storage.MigrateVolumeAnswer;
import com.cloud.agent.api.storage.MigrateVolumeCommand;
import com.cloud.agent.api.storage.ResizeVolumeAnswer;
import com.cloud.agent.api.storage.ResizeVolumeCommand;
import com.cloud.agent.api.to.DataTO;
import com.cloud.agent.api.to.DiskTO;
import com.cloud.agent.api.to.NfsTO;
import com.cloud.agent.api.to.NicTO;
import com.cloud.agent.api.to.VirtualMachineTO;
import com.cloud.storage.Storage;
import com.cloud.storage.Volume;
import com.cloud.vm.VirtualMachine;

/**
 * Deploying and running a VM on one Proxmox node: getting a template to the primary storage, creating the root volume (which in
 * Proxmox is a VM with its disk), and start, stop, reboot and delete.
 * Every method answers with the answer type CloudStack expects for its command, and turns a failed Proxmox call into a failed
 * answer carrying Proxmox's reason.
 */
class ProxmoxVmHandler {
    private static final Logger LOGGER = LogManager.getLogger(ProxmoxVmHandler.class);
    /** A new storage entry is mounted by the node a moment after it is added, so its content is polled for a while. */
    /** How long a guest is given to shut down by itself before Proxmox stops it by force. */
    static final int SHUTDOWN_TIMEOUT_SECONDS = 60;
    /** The name of a system VM or router (s-1-VM, v-1-VM, r-1-VM, b-1-VM): one letter and the id, where an instance has the account in it (i-2-10-VM). */
    static final Pattern SYSTEM_VM_NAME = Pattern.compile("[a-z]-\\d+-VM");
    /** The VM is created with this much memory and a small CPU count; the real size is set when it is started. */
    private static final String CREATE_MEMORY_MIB = "256";
    /** Several VMs created at once can be given the same free id (Proxmox does not reserve it), so a taken id is retried with a short pause. */
    private static final int CREATE_ATTEMPTS = 10;
    private static final long CREATE_RETRY_WAIT_MS = 500;
    private static final long GIB = 1024L * 1024 * 1024;
    /** How often the real state of a VM is looked at while waiting for a start, a stop or a move; an HA request is only queued by its task. */
    static final long VM_POLL_MS = 2000;
    /** The comment of the HA resources this plugin makes; one without it was made by an administrator and is never changed. */
    static final String HA_COMMENT = "CloudStack";
    /** How long after the end of a migration timeout a mark left by PrepareForMigrationCommand is still believed. */
    static final long MARK_MARGIN_MS = 300_000;

    private final Supplier<ProxmoxApiClient> clients;
    private final String node;
    /** The address of this node and the cluster's API port, for the websocket URL of a console on this node. */
    private final String nodeAddress;
    private final int apiPort;
    /** The value of the Authorization header that proves the API token, "PVEAPIToken=user@realm!token=secret". */
    private final Supplier<String> authorization;
    private final LongConsumer pauser;
    private final IntSupplier taskTimeoutSeconds;
    private final IntSupplier migrationTimeoutSeconds;
    private final BooleanSupplier manageHa;
    private LongSupplier clock = System::currentTimeMillis;
    /**
     * VMs this node was asked to prepare for a migration (name to the time the mark ends). A stop for such a VM that is running on another
     * node is the clean-up of a failed migration, see {@link #leftAloneAsMigrationCleanup}.
     */
    private final Map<String, Long> migrationMarks = new ConcurrentHashMap<>();
    private volatile ProxmoxSystemVms systemVms;
    private volatile ProxmoxTemplates templates;
    private volatile ProxmoxIsos isos;
    private volatile Supplier<String> controlBridge = () -> "cloud0";
    /** Whether the root volumes of a primary storage (its id) are full copies of the template VM (the setting proxmox.create.full.clone); without a setter, always. */
    private volatile LongPredicate fullClone = poolId -> true;

    ProxmoxVmHandler(Supplier<ProxmoxApiClient> clients, String node, String nodeAddress, int apiPort, Supplier<String> authorization,
            LongConsumer pauser, IntSupplier taskTimeoutSeconds) {
        this(clients, node, nodeAddress, apiPort, authorization, pauser, taskTimeoutSeconds, () -> 3600, () -> false);
    }

    ProxmoxVmHandler(Supplier<ProxmoxApiClient> clients, String node, String nodeAddress, int apiPort, Supplier<String> authorization,
            LongConsumer pauser, IntSupplier taskTimeoutSeconds, IntSupplier migrationTimeoutSeconds, BooleanSupplier manageHa) {
        this.clients = clients;
        this.nodeAddress = nodeAddress;
        this.apiPort = apiPort;
        this.authorization = authorization;
        this.node = node;
        this.pauser = pauser;
        this.taskTimeoutSeconds = taskTimeoutSeconds;
        this.migrationTimeoutSeconds = migrationTimeoutSeconds;
        LOGGER.info("The Proxmox plugin code for node {} is loaded from {}", node, codeLocation());
        this.manageHa = manageHa;
    }

    /** The setting {@code proxmox.create.full.clone} of a primary storage. */
    void setFullClone(LongPredicate fullClone) {
        this.fullClone = fullClone;
    }

    void setClock(LongSupplier clock) {
        this.clock = clock;
    }

    /** What happens after a system VM has started (the guest agent, the boot arguments, waiting for the VM). Without it system VMs are started but not set up. */
    void setSystemVms(ProxmoxSystemVms systemVms) {
        this.systemVms = systemVms;
    }

    /** The template VMs that cache the templates on the pools. Without it a template cannot be copied to a pool. */
    void setTemplates(ProxmoxTemplates templates) {
        this.templates = templates;
    }

    /** The ISOs of the secondary stores as CD-ROMs. Without it a VM with an ISO cannot be started or get one attached. */
    void setIsos(ProxmoxIsos isos) {
        this.isos = isos;
    }

    /** The name of the node's host-only bridge for the control NIC of system VMs (the setting {@code proxmox.control.bridge}). */
    void setControlBridge(Supplier<String> controlBridge) {
        this.controlBridge = controlBridge;
    }

    /** A system VM cannot start on a node that lacks the control bridge: the message says what to do about it. */
    private void checkControlBridge(ProxmoxApiClient client, String bridge) {
        for (ProxmoxApiClient.NodeBridge existing : client.listBridges(node)) {
            if (existing.getName().equals(bridge)) {
                return;
            }
        }
        throw new ProxmoxApiException(String.format("Proxmox node %s has no control bridge '%s', which the control NIC of a system VM or router needs. "
                + "Create it as described in the Proxmox plugin requirements (\"The link-local control bridge\"), on every node.", node, bridge));
    }

    private void waitFor(ProxmoxApiClient client, String upid) {
        client.waitForTask(upid, taskTimeoutSeconds.getAsInt());
    }

    /**
     * Waits until the VM is as wanted, looking at its real state: for a VM under Proxmox HA the start, stop and migrate calls end their task at
     * once and the work follows. The node the VM is expected on is asked first (that answer is exact; the cluster list can be seconds old),
     * then the cluster list, which also finds a VM that moved. A VM that is gone counts as stopped.
     */
    private void waitForVm(ProxmoxApiClient client, long vmid, String expectedNode, String what, int timeoutSeconds,
            Predicate<ProxmoxApiClient.VmLocation> done) {
        long attempts = Math.max(1, timeoutSeconds * 1000L / VM_POLL_MS);
        for (long attempt = 0; attempt < attempts; attempt++) {
            ProxmoxApiClient.VmLocation location = null;
            String status = expectedNode == null ? null : client.getVmStatus(expectedNode, vmid);
            if (status != null) {
                location = new ProxmoxApiClient.VmLocation(vmid, null, expectedNode, status);
            } else {
                location = client.findVm(vmid);
            }
            if (done.test(location)) {
                return;
            }
            pauser.accept(VM_POLL_MS);
        }
        throw new ProxmoxApiException(String.format("Proxmox VM %d did not %s within %d seconds", vmid, what, timeoutSeconds));
    }

    /**
     * The VM as the cluster list shows it, with the state that its node reports now. Proxmox refreshes the cluster list (/cluster/resources) only
     * every ten seconds or so, so a VM that has just been stopped or started still shows its old state there, and a start that follows a stop
     * at once would be taken for "already running" and not done (lab 2026-11-11: a console proxy stopped at 22:20:12 and started at 22:20:15
     * was never started). The status of the node itself is current.
     */
    private static ProxmoxApiClient.VmLocation withLiveStatus(ProxmoxApiClient client, ProxmoxApiClient.VmLocation location) {
        String status = client.getVmStatus(location.getNode(), location.getVmid());
        return status == null || status.equals(location.getStatus())
                ? location : new ProxmoxApiClient.VmLocation(location.getVmid(), location.getName(), location.getNode(), status);
    }

    /**
     * Empties the boot arguments that a system VM keeps on its disk, as it is stopped. At its next boot the VM looks for a non-empty file and uses
     * whatever is there, so with the file of the last boot it would set up its network from the old arguments (the control address, the private
     * and public addresses) and only the arguments written later, once the guest agent answers, would reach its agent: the VM then has addresses
     * other than the ones CloudStack gave it (lab 2026-11-11: eth0 169.254.236.134 while the start command said 169.254.135.67). Without the file
     * the VM waits for the new one, as a new VM does. A VM that is stopped by force or crashes keeps its file; a failure here is only logged.
     */
    private void forgetBootArguments(ProxmoxApiClient client, ProxmoxApiClient.VmLocation location, String vmName) {
        if (vmName == null || !SYSTEM_VM_NAME.matcher(vmName).matches()) {
            return;
        }
        try {
            long pid = client.agentExec(location.getNode(), location.getVmid(), Arrays.asList("/bin/sh", "-c", "rm -f " + ProxmoxSystemVms.CMDLINE + " && sync"), null);
            for (int attempt = 0; attempt < 10; attempt++) {
                if (client.agentExecStatus(location.getNode(), location.getVmid(), pid).isExited()) {
                    return;
                }
                pauser.accept(300);
            }
        } catch (ProxmoxApiException e) {
            LOGGER.warn("Could not empty the boot arguments of {} before it stops, so its next start may set up its network from the old ones: {}", vmName, e.getMessage());
        }
    }

    private static boolean isStopped(ProxmoxApiClient.VmLocation location) {
        return location == null || !location.isRunning();
    }

    Answer copy(CopyCommand cmd) {
        DataTO src = cmd.getSrcTO();
        DataTO dest = cmd.getDestTO();
        try {
            if (src instanceof TemplateObjectTO && src.getDataStore() instanceof NfsTO && dest instanceof TemplateObjectTO
                    && dest.getDataStore() instanceof PrimaryDataStoreTO) {
                return copyTemplateToPrimary((TemplateObjectTO) src, (TemplateObjectTO) dest);
            }
            if (src instanceof TemplateObjectTO && src.getDataStore() instanceof PrimaryDataStoreTO && dest instanceof VolumeObjectTO) {
                return createRootVolume((TemplateObjectTO) src, (VolumeObjectTO) dest);
            }
            if (src instanceof VolumeObjectTO && dest instanceof VolumeObjectTO && src.getDataStore() instanceof PrimaryDataStoreTO
                    && dest.getDataStore() instanceof PrimaryDataStoreTO) {
                return copyDataVolume((VolumeObjectTO) src, (VolumeObjectTO) dest);
            }
            if (src instanceof VolumeObjectTO && dest instanceof TemplateObjectTO && src.getDataStore() instanceof PrimaryDataStoreTO
                    && dest.getDataStore() instanceof NfsTO) {
                ProxmoxTemplates made = templates;
                if (made == null) {
                    return new CopyCmdAnswer("Proxmox node " + node + " cannot make templates: no SSH login was given for it");
                }
                return made.createFromVolume((VolumeObjectTO) src, (TemplateObjectTO) dest, cmd.getWait());
            }
            return new CopyCmdAnswer("Copying " + (src == null ? null : src.getObjectType()) + " to " + (dest == null ? null : dest.getObjectType())
                    + " is not supported for Proxmox");
        } catch (ProxmoxApiException | ProxmoxSshException | IllegalArgumentException e) {
            LOGGER.error("Proxmox node {} could not complete {}: {}", node, cmd.getClass().getSimpleName(), e.getMessage());
            return new CopyCmdAnswer(e.getMessage());
        }
    }

    /**
     * Copies a data volume that no running VM uses to another primary storage (CloudStack's "migrate volume" of a detached volume). The holder VM of
     * the account lists the volume, and Proxmox copies that entry to the other storage (move_disk of an "unusedN" entry, which needs no running VM).
     * The source is not removed here: it stays listed as another "unusedN" and CloudStack's DeleteCommand for the old volume takes it away, so a
     * failed copy loses nothing. The new volume is named by Proxmox ("&lt;holder&gt;/vm-&lt;holder&gt;-disk-&lt;n&gt;.qcow2") and the answer carries it.
     */
    private Answer copyDataVolume(VolumeObjectTO src, VolumeObjectTO dest) {
        if (!isHolderAccount(src.getAccountId())) {
            return new CopyCmdAnswer("The volume " + src.getUuid() + " has no account that Proxmox can hold data volumes for");
        }
        ProxmoxApiClient client = clients.get();
        String destStorage = ProxmoxStorageNames.storageId(((PrimaryDataStoreTO) dest.getDataStore()).getUuid());
        String srcId = resolveVolumeId(client, src);
        if (srcId.startsWith(destStorage + ":")) {
            return new CopyCmdAnswer("The volume " + src.getUuid() + " is on " + destStorage + " already");
        }
        if (client.getImageInfo(node, srcId) == null) {
            return new CopyCmdAnswer("Proxmox has no disk image " + srcId + " to copy");
        }
        long holderVmid = ProxmoxVmConfig.holderVmId(src.getAccountId());
        ProxmoxHolderVms holders = new ProxmoxHolderVms(client, taskTimeoutSeconds);
        String newId = holders.withLock(holderVmid, () -> {
            ProxmoxApiClient.VmLocation holder = holders.ensureHolder(src.getAccountId(), node);
            String entry = holders.adopt(holder, srcId);
            client.waitForTask(client.moveDisk(node, holderVmid, entry, destStorage, false), migrationTimeoutSeconds.getAsInt());
            return ProxmoxHolderVms.volumeIdOf(client.getVmConfig(node, holderVmid).get(entry));
        });
        if (newId == null || !newId.startsWith(destStorage + ":")) {
            return new CopyCmdAnswer("Proxmox copied " + srcId + " but the holder VM " + holderVmid + " does not list the copy on " + destStorage);
        }
        ProxmoxApiClient.ImageInfo copy = client.getImageInfo(node, newId);
        VolumeObjectTO moved = new VolumeObjectTO();
        moved.setPath(StringUtils.substringAfter(newId, ":"));
        moved.setSize(copy == null ? src.getSize() : Long.valueOf(copy.getSize()));
        moved.setFormat(Storage.ImageFormat.QCOW2);
        LOGGER.info("Copied data volume {} to {}", srcId, newId);
        return new CopyCmdAnswer(moved);
    }

    /**
     * The template is made on the pool as a Proxmox template VM (ProxmoxTemplates); the answer is the path that core keeps for it and hands back when a
     * root volume is created (createRootVolume).
     */
    private Answer copyTemplateToPrimary(TemplateObjectTO template, TemplateObjectTO destination) {
        ProxmoxTemplates made = templates;
        if (made == null) {
            return new CopyCmdAnswer("Proxmox node " + node + " cannot make templates on a pool: no SSH login was given for it");
        }
        return made.copyToPrimary(template, destination);
    }

    /**
     * The root volume of a VM is created as the VM itself: a clone of the template VM that caches the template on the pool (ProxmoxTemplates), found by
     * the path that core keeps (the base disk of the template VM). A deploy needs no SSH login and no secondary store; it fails, and says so, when the
     * template VM was removed outside CloudStack. The volume path is the disk's place in the primary storage ("&lt;vmid&gt;/vm-&lt;vmid&gt;-disk-0.qcow2"), which carries the VM id
     * the later commands need. A template that was copied before template VMs (a legacy path) is imported from its storage entry while that exists.
     */
    private Answer createRootVolume(TemplateObjectTO template, VolumeObjectTO volume) {
        String templatePath = template.getPath();
        if (ProxmoxTemplates.isTemplatePath(templatePath)) {
            ProxmoxTemplates made = templates;
            if (made == null) {
                return new CopyCmdAnswer("Proxmox node " + node + " cannot make templates on a pool: no SSH login was given for it");
            }
            PrimaryDataStoreTO pool = (PrimaryDataStoreTO) volume.getDataStore();
            String poolUuid = pool.getUuid();
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation templateVm = made.requireTemplateVm(poolUuid, templatePath);
            String poolStorage = ProxmoxStorageNames.storageId(poolUuid);
            String name = StringUtils.defaultIfBlank(volume.getVmName(), "cs-" + volume.getUuid());
            boolean linked = ProxmoxCloneMode.linked(fullClone.test(pool.getId()), volume.getProvisioningType());
            LOGGER.info("Making the root volume of {} as a {} clone of the template VM {} on {}", name, linked ? "linked" : "full", templateVm.getVmid(), poolStorage);
            return new CopyCmdAnswer(createVmWithRootDisk(client, volume, name,
                    vmid -> client.cloneVm(templateVm.getNode(), templateVm.getVmid(), vmid, name, !linked, node, poolStorage)));
        }
        String templateVolume = templatePath;
        String templateEntry = StringUtils.substringBefore(StringUtils.defaultString(templateVolume), ":");
        if (!ProxmoxStorageNames.isTemplateStorageId(templateEntry) || !templateVolume.contains(":")) {
            return new CopyCmdAnswer("The template path " + templateVolume + " is not one this plugin made (a Proxmox template VM, or a template volume of a "
                    + "storage entry from an earlier version)");
        }
        ProxmoxApiClient client = clients.get();
        if (client.findStorage(templateEntry) == null) {
            return new CopyCmdAnswer(String.format("Proxmox has no storage entry %s for the template %s: it was removed; remove the template "
                    + "from the primary storage so that it is made available again", templateEntry, templateVolume));
        }
        String poolStorage = ProxmoxStorageNames.storageId(((PrimaryDataStoreTO) volume.getDataStore()).getUuid());
        return new CopyCmdAnswer(createVmWithRootDisk(client, volume, poolStorage + ":0,import-from=" + templateVolume + ",format=qcow2"));
    }

    /**
     * Creates a volume on the primary storage. A root volume is a blank VM (a VM deployed from an ISO): the same VM as for a template, with an empty disk
     * of the volume's size rounded up to whole GiB. A data volume is a disk image owned by the account's holder vmid (see createDataVolume).
     */
    Answer createObject(CreateObjectCommand cmd) {
        DataTO data = cmd.getData();
        if (!(data instanceof VolumeObjectTO) || !(data.getDataStore() instanceof PrimaryDataStoreTO)) {
            return Answer.createUnsupportedCommandAnswer(cmd);
        }
        VolumeObjectTO volume = (VolumeObjectTO) data;
        if (volume.getVolumeType() != Volume.Type.ROOT && volume.getVolumeType() != Volume.Type.DATADISK) {
            return Answer.createUnsupportedCommandAnswer(cmd);
        }
        if (volume.getSize() == null || volume.getSize() <= 0) {
            return new CreateObjectAnswer("The volume has no size");
        }
        try {
            String poolStorage = ProxmoxStorageNames.storageId(((PrimaryDataStoreTO) volume.getDataStore()).getUuid());
            long gib = (volume.getSize() + GIB - 1) / GIB;
            if (volume.getVolumeType() == Volume.Type.DATADISK) {
                return new CreateObjectAnswer(createDataVolume(clients.get(), volume, poolStorage, gib));
            }
            return new CreateObjectAnswer(createVmWithRootDisk(clients.get(), volume, poolStorage + ":" + gib + ",format=qcow2"));
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not create the volume: {}", node, e.getMessage());
            return new CreateObjectAnswer(e.getMessage());
        }
    }

    /**
     * A data volume is a disk image owned by the holder vmid of the account ("900000000 + account id"), named after the CloudStack volume, so it belongs
     * to no VM: it can be attached to any, survives the deletion of an instance, and leaves no "unused" entry when it is detached.
     * Idempotent: an image that exists already (a repeated command) is answered as it is.
     */
    private VolumeObjectTO createDataVolume(ProxmoxApiClient client, VolumeObjectTO volume, String poolStorage, long gib) {
        String path = ProxmoxVmConfig.dataVolumePath(volume.getAccountId(), volume.getUuid());
        String volumeId = poolStorage + ":" + path;
        ProxmoxApiClient.ImageInfo existing = client.getImageInfo(node, volumeId);
        long size;
        if (existing == null) {
            client.allocateImage(node, poolStorage, ProxmoxVmConfig.holderVmId(volume.getAccountId()), StringUtils.substringAfter(path, "/"), gib);
            size = gib * GIB;
            LOGGER.info("Created Proxmox data volume {}", volumeId);
        } else {
            size = existing.getSize();
        }
        VolumeObjectTO created = new VolumeObjectTO();
        created.setPath(path);
        created.setSize(size);
        created.setFormat(Storage.ImageFormat.QCOW2);
        return created;
    }

    /**
     * Creates the Proxmox VM that a root volume is, with {@code diskOption} as its root disk ("&lt;pool entry&gt;:0,import-from=..." for a template,
     * "&lt;pool entry&gt;:&lt;GiB&gt;" for a blank disk), grows the disk to the volume's size, and returns the volume as CloudStack stores it. The volume
     * path is the disk's place in the primary storage ("&lt;vmid&gt;/vm-&lt;vmid&gt;-disk-0.qcow2"), which carries the VM id the later commands need.
     */
    private VolumeObjectTO createVmWithRootDisk(ProxmoxApiClient client, VolumeObjectTO volume, String diskOption) {
        Map<String, String> params = new LinkedHashMap<>();
        String name = StringUtils.defaultIfBlank(volume.getVmName(), "cs-" + volume.getUuid());
        params.put("name", name);
        params.put("memory", CREATE_MEMORY_MIB);
        params.put(ProxmoxVmConfig.ROOT_DISK, diskOption);
        return createVmWithRootDisk(client, volume, name, vmid -> client.createVm(node, vmid, params));
    }

    /**
     * As above, with the VM made by {@code creator}, which starts the creation of the VM with the given id (a create, or a clone of a template VM)
     * and returns the task id. The creation is tried again with a new id when another caller was given the id a moment ago, or when Proxmox's lock on
     * the pool (taken to allocate a disk) was not free in time because many clones run at once on one pool; nothing was copied then. The size of the
     * volume is taken from the image, not from the configuration: the configuration has the size asked for when the disk was made (a clone of a template
     * VM has that of the template VM's blank disk, rounded up to whole GiB), while the image is what the guest gets and what the volume must be grown from.
     */
    private VolumeObjectTO createVmWithRootDisk(ProxmoxApiClient client, VolumeObjectTO volume, String name, LongFunction<String> creator) {
        long vmid = 0;
        for (int attempt = 1; attempt <= CREATE_ATTEMPTS; attempt++) {
            vmid = client.nextVmId();
            if (ProxmoxVmConfig.isReservedVmId(vmid)) {
                throw new ProxmoxApiException("Proxmox offered the VM id " + vmid + ", which is in the range 900000001 to 999999999 that CloudStack keeps for the owners of data volumes");
            }
            try {
                waitFor(client, creator.apply(vmid));
                break;
            } catch (ProxmoxApiException e) {
                boolean taken = e.getMessage() != null && e.getMessage().contains("already exists");
                boolean busy = e.getMessage() != null && (e.getMessage().contains("lock request timeout") || e.getMessage().contains("locked command timed out"));
                destroyQuietly(client, vmid, taken);
                if (!(taken || busy) || attempt == CREATE_ATTEMPTS) {
                    throw e;
                }
                pauser.accept(CREATE_RETRY_WAIT_MS * attempt);
            }
        }
        Map<String, String> config = client.getVmConfig(node, vmid);
        String disk = config.get(ProxmoxVmConfig.ROOT_DISK);
        if (disk == null) {
            destroyQuietly(client, vmid, false);
            throw new ProxmoxApiException("Proxmox created VM " + vmid + " without a root disk");
        }
        long size = ProxmoxVmConfig.diskSizeBytes(disk);
        ProxmoxApiClient.ImageInfo image = client.getImageInfo(node, StringUtils.substringBefore(disk, ","));
        if (image != null && image.getSize() > 0) {
            size = image.getSize();
        }
        if (volume.getSize() != null && volume.getSize() > size) {
            try {
                waitFor(client, client.resizeDisk(node, vmid, ProxmoxVmConfig.ROOT_DISK, Long.toString(volume.getSize())));
                size = volume.getSize();
            } catch (ProxmoxApiException e) {
                destroyQuietly(client, vmid, false);
                throw e;
            }
        }
        VolumeObjectTO created = new VolumeObjectTO();
        created.setPath(ProxmoxVmConfig.diskPath(disk));
        created.setSize(size);
        created.setFormat(Storage.ImageFormat.QCOW2);
        LOGGER.info("Created Proxmox VM {} ({}) with root disk {} on node {}", vmid, name, created.getPath(), node);
        return created;
    }

    /** Removes what a failed creation may have left behind. Does nothing when the id belongs to someone else's VM ({@code idWasTaken}). */
    private void destroyQuietly(ProxmoxApiClient client, long vmid, boolean idWasTaken) {
        if (idWasTaken || vmid == 0) {
            return;
        }
        try {
            ProxmoxApiClient.VmLocation vm = client.findVm(vmid);
            if (vm != null) {
                waitFor(client, client.destroyVm(vm.getNode(), vmid));
            }
        } catch (ProxmoxApiException e) {
            LOGGER.warn("Could not remove the partly created Proxmox VM {}: {}", vmid, e.getMessage());
        }
    }

    /**
     * Starts the VM. A stopped VM that was created on another node moves here first ({@link #moveStoppedVmHere}). The drives follow the command: a data
     * volume or a CD-ROM disc that the VM has from an earlier start but that the command does not list was detached meanwhile, so it is removed
     * ({@link #removeDetachedDrives}).
     */
    Answer start(StartCommand cmd) {
        VirtualMachineTO vm = cmd.getVirtualMachine();
        try {
            Long vmid = rootVmId(vm);
            if (vmid == null) {
                return new StartAnswer(cmd, "The root volume of " + vm.getName() + " does not belong to a Proxmox VM");
            }
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVm(vmid);
            if (location == null) {
                return new StartAnswer(cmd, "Proxmox has no VM " + vmid + " for " + vm.getName());
            }
            location = withLiveStatus(client, location);
            if (location.isRunning()) {
                return new StartAnswer(cmd);
            }
            if (!node.equals(location.getNode())) {
                moveStoppedVmHere(client, vm.getName(), vmid, location.getNode());
            }
            Map<String, String> cdroms = cdromDrives(client, vm);
            String rootDrive = ProxmoxVmConfig.rootDiskDrive(vm);
            String control = null;
            if (ProxmoxVmConfig.isSystemVm(vm)) {
                control = controlBridge.get();
                checkControlBridge(client, control);
            }
            Map<String, String> options = ProxmoxVmConfig.startOptions(vm, cpuCapacityMhz(client), cdroms, rootDrive, control);
            Map<String, String> dataDrives = dataDrives(client, vm, rootDrive);
            giveBackStaleDataDisks(client, location, vm, rootDrive, dataDrives);
            Map<String, String> current = client.getVmConfig(node, vmid);
            moveRootDisk(options, current, rootVolumePath(vm), rootDrive, vm.getName());
            applyRootDriveOptions(options, current, vm, rootDrive);
            options.putAll(dataDrives);
            removeDetachedDrives(options, current, dataDrives, cdroms, rootDrive);
            client.updateVmConfig(node, vmid, options);
            waitFor(client, client.startVm(node, vmid));
            waitForVm(client, vmid, node, "start on node " + node, taskTimeoutSeconds.getAsInt(), l -> l != null && node.equals(l.getNode()) && l.isRunning());
            checkCdromDrives(client, vm.getName(), vmid, cdroms);
            releaseIsos(ProxmoxIsos.boundNames(current));
            applyHaFlag(client, vm, vmid);
            if (ProxmoxVmConfig.isSystemVm(vm) && systemVms != null) {
                String problem = systemVms.afterStart(client, vm, node, vmid);
                if (problem != null) {
                    LOGGER.error("Proxmox node {} started {} but it is not usable: {}", node, vm.getName(), problem);
                    return new StartAnswer(cmd, problem);
                }
            }
            return new StartAnswer(cmd);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not start {}: {}", node, vm.getName(), e.getMessage());
            return new StartAnswer(cmd, e.getMessage());
        }
    }

    /** The file or directory this class was loaded from, for the log: it shows which build a running management server really uses. */
    private static String codeLocation() {
        try {
            return String.valueOf(ProxmoxVmHandler.class.getProtectionDomain().getCodeSource().getLocation());
        } catch (SecurityException | NullPointerException e) {
            return "an unknown location";
        }
    }

    /** Logs the CD-ROM drives that hold an ISO after a start, and warns when the VM has another value than the one the start asked for. */
    private void checkCdromDrives(ProxmoxApiClient client, String vmName, long vmid, Map<String, String> wanted) {
        Map<String, String> actual = client.getVmConfig(node, vmid);
        for (Map.Entry<String, String> drive : wanted.entrySet()) {
            String has = actual == null ? null : actual.get(drive.getKey());
            if (!ProxmoxVmConfig.EMPTY_CDROM.equals(drive.getValue()) || (has != null && !ProxmoxVmConfig.EMPTY_CDROM.equals(has))) {
                if (drive.getValue().equals(has)) {
                    LOGGER.info("{} has the CD-ROM drive {} as {}", vmName, drive.getKey(), has);
                } else {
                    LOGGER.warn("{} was started with the CD-ROM drive {} as {}, but the VM has {}", vmName, drive.getKey(), drive.getValue(), has);
                }
            }
        }
    }

    /**
     * The CD-ROM drives of a start command: for every ISO disk (CloudStack sends one per slot, an empty one where nothing is attached) the drive and
     * its value; the ISOs get their storage entry first. A slot can be listed twice, the config drive of the instance (slot 4) and then the empty
     * slot, so an empty entry never replaces an ISO.
     */
    private Map<String, String> cdromDrives(ProxmoxApiClient client, VirtualMachineTO vm) {
        Map<String, String> drives = new LinkedHashMap<>();
        if (vm.getDisks() == null) {
            return drives;
        }
        List<String> received = new ArrayList<>();
        for (DiskTO disk : vm.getDisks()) {
            if (disk.getType() != Volume.Type.ISO) {
                continue;
            }
            TemplateObjectTO iso = disk.getData() instanceof TemplateObjectTO ? (TemplateObjectTO) disk.getData() : null;
            received.add(disk.getDiskSeq() + "=" + (iso == null || StringUtils.isBlank(iso.getPath()) ? "empty" : iso.getPath()));
            String drive = ProxmoxVmConfig.cdromDrive(disk.getDiskSeq());
            if (iso == null || StringUtils.isBlank(iso.getPath())) {
                drives.putIfAbsent(drive, ProxmoxVmConfig.EMPTY_CDROM);
            } else {
                drives.put(drive, ProxmoxVmConfig.cdromValue(isoVolume(iso)));
            }
        }
        LOGGER.info("Start of {}: the ISO disks of the command are {}, the CD-ROM drives {}", vm.getName(), received, drives);
        return drives;
    }

    /** What the node can deliver, cores times MHz; 0 when unknown. */
    private long cpuCapacityMhz(ProxmoxApiClient client) {
        ProxmoxApiClient.NodeStatus status = client.getNodeStatus(node);
        return status == null ? 0 : status.getCpus() * status.getCpuMhz();
    }

    /**
     * The root disk is created on scsi0; a guest without a driver for that (the detail "rootDiskController") has it on another drive. Proxmox moves
     * a disk between drives in one call that deletes the old drive and sets the new one to the same volume (lab I9); the size is kept.
     */
    private void moveRootDisk(Map<String, String> options, Map<String, String> current, String volumePath, String wanted, String vmName) {
        String drive = ProxmoxVmConfig.rootDriveOf(current, volumePath);
        if (drive == null) {
            if (!ProxmoxVmConfig.ROOT_DISK.equals(wanted)) {
                throw new ProxmoxApiException("The root disk " + volumePath + " of " + vmName + " is not on a drive of the VM: cannot move it to " + wanted);
            }
            return;
        }
        if (!drive.equals(wanted)) {
            addDelete(options, drive);
            options.put(wanted, StringUtils.substringBefore(current.get(drive), ","));
            LOGGER.info("Moving the root disk of {} from {} to {}", vmName, drive, wanted);
        }
    }

    /** Adds a drive to the list of settings a configuration change deletes. */
    private static void addDelete(Map<String, String> options, String drive) {
        String deletes = options.get("delete");
        options.put("delete", deletes == null ? drive : deletes + "," + drive);
    }

    /**
     * The limits and the cache mode of the disk offering are options of the root drive as well. They are applied when the VM starts, and only when
     * the offering has some and the drive does not have them yet (the drive is set again with its volume, and Proxmox adds the size itself).
     */
    private void applyRootDriveOptions(Map<String, String> options, Map<String, String> current, VirtualMachineTO vm, String rootDrive) {
        VolumeObjectTO root = rootVolume(vm);
        if (root == null) {
            return;
        }
        String wanted = ProxmoxVmConfig.driveOptions(root);
        if (wanted.isEmpty()) {
            return;
        }
        String base = options.containsKey(rootDrive) ? options.get(rootDrive) : current.get(rootDrive);
        if (base == null || (!options.containsKey(rootDrive) && ProxmoxVmConfig.driveHasOptions(base, wanted))) {
            return;
        }
        options.put(rootDrive, StringUtils.substringBefore(base, ",") + wanted);
    }

    /** The drive and value for every data volume of a start command; fails on a slot that is used twice or that the controller does not have. */
    private Map<String, String> dataDrives(ProxmoxApiClient client, VirtualMachineTO vm, String rootDrive) {
        Map<String, String> drives = new LinkedHashMap<>();
        if (vm.getDisks() == null) {
            return drives;
        }
        for (DiskTO disk : vm.getDisks()) {
            if (disk.getType() != Volume.Type.DATADISK || !(disk.getData() instanceof VolumeObjectTO)) {
                continue;
            }
            VolumeObjectTO volume = (VolumeObjectTO) disk.getData();
            String drive = ProxmoxVmConfig.dataDrive(disk.getDiskSeq(), vm.getDetails());
            if (drive.equals(rootDrive) || drives.containsKey(drive)) {
                throw new ProxmoxApiException("The drive " + drive + " of " + vm.getName() + " is used by two disks");
            }
            drives.put(drive, resolveVolumeId(client, volume) + ProxmoxVmConfig.driveOptions(volume));
        }
        return drives;
    }

    /** The volume id in Proxmox: "&lt;pool entry&gt;:&lt;path&gt;". */
    private static String volumeId(VolumeObjectTO volume) {
        if (StringUtils.isBlank(volume.getPath()) || !(volume.getDataStore() instanceof PrimaryDataStoreTO)) {
            throw new ProxmoxApiException("The volume " + volume.getUuid() + " has no path on a primary storage");
        }
        return ProxmoxStorageNames.storageId(((PrimaryDataStoreTO) volume.getDataStore()).getUuid()) + ":" + volume.getPath();
    }

    private static final Pattern INSTANCE_NAME = Pattern.compile("^i-(\\d+)-\\d+-.*");

    /** The account of an instance from its name "i-&lt;account&gt;-&lt;id&gt;-VM" (a resize command carries no account), or null. */
    private static Long accountOfInstance(String instanceName) {
        Matcher matcher = INSTANCE_NAME.matcher(StringUtils.defaultString(instanceName));
        return matcher.matches() ? Long.valueOf(matcher.group(1)) : null;
    }

    private static boolean isHolderAccount(Long accountId) {
        return accountId != null && accountId >= 1 && accountId <= ProxmoxVmConfig.MAX_ACCOUNT_ID;
    }

    /**
     * The volume id that the path of a data volume stands for now. Core keeps the path it was given, and a volume that the plugin handed to the
     * holder VM when no answer could carry the new path has another one (the alias map). The alias
     * map is read first, not only when the image is missing: the old path names the id of an instance that is gone, and Proxmox can give that id to
     * a new VM whose disk would then be taken for the volume.
     */
    private String resolveVolumeId(ProxmoxApiClient client, String volumeId, Long accountId) {
        if (!isHolderAccount(accountId)) {
            return volumeId;
        }
        return new ProxmoxHolderVms(client, taskTimeoutSeconds).resolve(accountId, volumeId);
    }

    private String resolveVolumeId(ProxmoxApiClient client, VolumeObjectTO volume) {
        return resolveVolumeId(client, volumeId(volume), volume.getAccountId());
    }

    private static VolumeObjectTO rootVolume(VirtualMachineTO vm) {
        if (vm.getDisks() != null) {
            for (DiskTO disk : vm.getDisks()) {
                if (disk.getType() == Volume.Type.ROOT && disk.getData() instanceof VolumeObjectTO) {
                    return (VolumeObjectTO) disk.getData();
                }
            }
        }
        return null;
    }

    private static String rootVolumePath(VirtualMachineTO vm) {
        if (vm.getDisks() != null) {
            for (DiskTO disk : vm.getDisks()) {
                if (disk.getType() == Volume.Type.ROOT && disk.getData() instanceof VolumeObjectTO) {
                    return ((VolumeObjectTO) disk.getData()).getPath();
                }
            }
        }
        return null;
    }

    private static Long rootVmId(VirtualMachineTO vm) {
        if (vm.getDisks() == null) {
            return null;
        }
        for (DiskTO disk : vm.getDisks()) {
            if (disk.getType() == Volume.Type.ROOT && disk.getData() instanceof VolumeObjectTO) {
                return ProxmoxVmConfig.vmIdOfVolumePath(((VolumeObjectTO) disk.getData()).getPath());
            }
        }
        return null;
    }

    /**
     * Adds a network interface to a VM, running or stopped (a VPC tier or a public network for a router, "add network" for an instance). The
     * interface is {@code net<device id>} on the bridge of the traffic label with the VLAN tag of the network, as at start; when that key is
     * taken the next free one is used. An interface with the MAC address that the VM already has is a success (core may repeat the command).
     * On a running VM Proxmox plugs it at once when the VM's {@code hotplug} option includes the network (the default; lab S6).
     */
    Answer plugNic(PlugNicCommand cmd) {
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new PlugNicAnswer(cmd, false, "Proxmox has no VM " + cmd.getVmName());
            }
            NicTO nic = cmd.getNic();
            Map<String, String> config = client.getVmConfig(location.getNode(), location.getVmid());
            List<ProxmoxRouterNics.Nic> nics = ProxmoxRouterNics.parse(config);
            if (ProxmoxRouterNics.numberOf(nics, nic.getMac()) != null) {
                return new PlugNicAnswer(cmd, true, "success");
            }
            String model = cmd.getVMType() != null && cmd.getVMType() != VirtualMachine.Type.User ? "virtio" : ProxmoxVmConfig.nicModel(cmd.getDetails());
            String key = config.containsKey("net" + nic.getDeviceId()) ? "net" + ProxmoxRouterNics.nextIndex(nics) : "net" + nic.getDeviceId();
            client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap(key, ProxmoxVmConfig.netOption(nic, model, nic.getName())));
            LOGGER.info("Plugged the network interface {} ({}) into {}", key, nic.getMac(), cmd.getVmName());
            return new PlugNicAnswer(cmd, true, "success");
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not plug a network interface into {}: {}", node, cmd.getVmName(), e.getMessage());
            return new PlugNicAnswer(cmd, false, "Plug Nic failed: " + e.getMessage() + " (the option hotplug of the VM must include network)");
        }
    }

    /** Removes the network interface with the MAC address of the command; a VM that does not have it is a success, as on KVM. */
    Answer unplugNic(UnPlugNicCommand cmd) {
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new UnPlugNicAnswer(cmd, true, "success");
            }
            List<ProxmoxRouterNics.Nic> nics = ProxmoxRouterNics.parse(client.getVmConfig(location.getNode(), location.getVmid()));
            Integer position = ProxmoxRouterNics.numberOf(nics, cmd.getNic().getMac());
            if (position != null) {
                client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap("delete", "net" + ProxmoxRouterNics.indexAt(nics, position)));
                LOGGER.info("Removed the network interface net{} ({}) of {}", ProxmoxRouterNics.indexAt(nics, position), cmd.getNic().getMac(), cmd.getVmName());
            }
            return new UnPlugNicAnswer(cmd, true, "success");
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not remove a network interface of {}: {}", node, cmd.getVmName(), e.getMessage());
            return new UnPlugNicAnswer(cmd, false, "Unplug Nic failed: " + e.getMessage());
        }
    }

    /** Stops the VM by a shutdown (a forced stop powers it off). For a VM under Proxmox HA the task only queues the stop, so the state is waited for. */
    Answer stop(StopCommand cmd) {
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new StopAnswer(cmd, "Proxmox has no VM " + cmd.getVmName() + ", nothing to stop", true);
            }
            if (leftAloneAsMigrationCleanup(cmd.getVmName(), location)) {
                return new StopAnswer(cmd, cmd.getVmName() + " is running on node " + location.getNode() + ", the source of a failed migration; "
                        + "it was not touched", true);
            }
            location = withLiveStatus(client, location);
            if (!location.isRunning()) {
                return new StopAnswer(cmd, cmd.getVmName() + " is already stopped", true);
            }
            if (!cmd.isForceStop()) {
                forgetBootArguments(client, location, cmd.getVmName());
            }
            String task = cmd.isForceStop() ? client.stopVm(location.getNode(), location.getVmid())
                    : client.shutdownVm(location.getNode(), location.getVmid(), SHUTDOWN_TIMEOUT_SECONDS);
            waitFor(client, task);
            waitForVm(client, location.getVmid(), location.getNode(), "stop", taskTimeoutSeconds.getAsInt(), ProxmoxVmHandler::isStopped);
            return new StopAnswer(cmd, "Stopped " + cmd.getVmName(), true);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not stop {}: {}", node, cmd.getVmName(), e.getMessage());
            return new StopAnswer(cmd, e.getMessage(), false);
        }
    }

    Answer reboot(RebootCommand cmd) {
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new RebootAnswer(cmd, "Proxmox has no VM " + cmd.getVmName(), false);
            }
            if (leftAloneAsMigrationCleanup(cmd.getVmName(), location)) {
                return new RebootAnswer(cmd, cmd.getVmName() + " is running on node " + location.getNode() + ", the source of a failed migration; "
                        + "it was not touched", true);
            }
            waitFor(client, client.rebootVm(location.getNode(), location.getVmid()));
            return new RebootAnswer(cmd, "Rebooted " + cmd.getVmName(), true);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not reboot {}: {}", node, cmd.getVmName(), e.getMessage());
            return new RebootAnswer(cmd, e.getMessage(), false);
        }
    }

    /**
     * A stop or reboot that arrives on the destination of a migration, for a VM that is running on another node, is what core sends after a
     * failed migration (it cannot be told from a user's stop by the command); the VM is still
     * running on the source and must be left alone. The mark made by PrepareForMigrationCommand is what tells the two apart, and is used up.
     */
    private boolean leftAloneAsMigrationCleanup(String vmName, ProxmoxApiClient.VmLocation location) {
        Long until = migrationMarks.get(vmName);
        if (until == null) {
            return false;
        }
        if (until < clock.getAsLong()) {
            migrationMarks.remove(vmName);
            return false;
        }
        if (node.equals(location.getNode())) {
            return false;
        }
        migrationMarks.remove(vmName);
        LOGGER.info("Leaving {} alone on node {}: node {} was prepared as the target of a migration that did not complete", vmName,
                location.getNode(), node);
        return true;
    }

    /**
     * Puts the VM under Proxmox HA when the offering has HA enabled, and takes a resource made by this plugin away when it does not. Only with
     * the setting proxmox.ha.manage; a resource that an administrator made (another comment) is never changed. A VM whose owner believes it
     * is protected must not run unprotected, so a failure to create the resource fails the start.
     */
    private void applyHaFlag(ProxmoxApiClient client, VirtualMachineTO vm, long vmid) {
        if (!manageHa.getAsBoolean()) {
            return;
        }
        try {
            ProxmoxApiClient.HaResource existing = client.findHaResource(vmid);
            if (vm.isEnableHA()) {
                if (existing == null) {
                    client.createHaResource(vmid, HA_COMMENT);
                    LOGGER.info("Put Proxmox VM {} ({}) under Proxmox HA", vmid, vm.getName());
                }
            } else if (existing != null && HA_COMMENT.equals(existing.getComment())) {
                client.deleteHaResource(vmid);
                LOGGER.info("Took Proxmox VM {} ({}) out of Proxmox HA: its offering no longer has HA", vmid, vm.getName());
            }
        } catch (ProxmoxApiException e) {
            if (!vm.isEnableHA()) {
                LOGGER.warn("Could not check the Proxmox HA resource of {}: {}", vm.getName(), e.getMessage());
                return;
            }
            String reason = e.getStatusCode() == 403 ? "the API token needs the privileges Sys.Audit and Sys.Console on / (see the Proxmox plugin "
                    + "requirements)" : e.getMessage();
            throw new ProxmoxApiException("Proxmox HA could not be enabled for " + vm.getName() + ": " + reason, e.getStatusCode(), e);
        }
    }

    /**
     * The Proxmox volume of an ISO on the secondary store, after its file was bound from the store on this node (ProxmoxIsos). Fails with the reason
     * when that cannot be done, so a start or an attach does not go on without the ISO.
     */
    private String isoVolume(TemplateObjectTO iso) {
        ProxmoxIsos made = isos;
        if (made == null) {
            throw new ProxmoxApiException("Proxmox node " + node + " cannot make an ISO available: no SSH login was given for it");
        }
        return made.volume(iso);
    }

    /**
     * Puts the ISO in the CD-ROM drive of its slot. A drive cannot be added to a running VM (Proxmox keeps the change pending until a restart), so
     * for a running VM the drive must already be in the running configuration; the drives are made when the VM starts.
     */
    Answer attachIso(AttachCommand cmd) {
        DiskTO disk = cmd.getDisk();
        if (disk == null || disk.getType() != Volume.Type.ISO || !(disk.getData() instanceof TemplateObjectTO)) {
            return Answer.createUnsupportedCommandAnswer(cmd);
        }
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new Answer(cmd, false, "Proxmox has no VM " + cmd.getVmName());
            }
            String drive = ProxmoxVmConfig.cdromDrive(disk.getDiskSeq());
            if (location.isRunning() && !ProxmoxVmConfig.isCdrom(client.getRunningVmConfig(location.getNode(), location.getVmid()).get(drive))) {
                return new Answer(cmd, false, String.format("%s has no CD-ROM drive %s while it runs, and Proxmox cannot add one to a running VM: stop and "
                        + "start the instance (the drives are made when it starts)", cmd.getVmName(), drive));
            }
            String volume = isoVolume((TemplateObjectTO) disk.getData());
            client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap(drive, ProxmoxVmConfig.cdromValue(volume)));
            LOGGER.info("Attached {} to {} as {}", volume, cmd.getVmName(), drive);
            return new Answer(cmd, true, "Attached " + volume + " as " + drive);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not attach an ISO to {}: {}", node, cmd.getVmName(), e.getMessage());
            return new Answer(cmd, false, e.getMessage());
        }
    }

    /** The name of the bound file of an ISO (what a drive holds since step 3), or null when it has none (no SSH login, or an ISO that cannot be bound). */
    private String boundName(TemplateObjectTO iso) {
        try {
            return isos == null ? null : isos.nameOf(iso);
        } catch (ProxmoxApiException e) {
            return null;
        }
    }

    /** Ejects the disc and keeps the drive. A drive that is empty or holds another ISO is left as it is: there is nothing of this ISO to remove. */
    Answer detachIso(DettachCommand cmd) {
        DiskTO disk = cmd.getDisk();
        if (disk == null || disk.getType() != Volume.Type.ISO || !(disk.getData() instanceof TemplateObjectTO)) {
            return Answer.createUnsupportedCommandAnswer(cmd);
        }
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new Answer(cmd, true, "Proxmox has no VM " + cmd.getVmName() + ", nothing to detach");
            }
            String drive = ProxmoxVmConfig.cdromDrive(disk.getDiskSeq());
            String current = (location.isRunning() ? client.getRunningVmConfig(location.getNode(), location.getVmid())
                    : client.getVmConfig(location.getNode(), location.getVmid())).get(drive);
            String path = ((TemplateObjectTO) disk.getData()).getPath();
            String file = StringUtils.substringAfterLast(StringUtils.defaultString(path), "/");
            String bound = boundName((TemplateObjectTO) disk.getData());
            boolean holdsThis = StringUtils.isBlank(file) || current != null && (current.contains(file) || bound != null && current.contains(bound));
            if (!ProxmoxVmConfig.isCdrom(current) || ProxmoxVmConfig.isEmptyCdrom(current) || !holdsThis) {
                return new Answer(cmd, true, "Drive " + drive + " does not hold this ISO, nothing to detach");
            }
            client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap(drive, ProxmoxVmConfig.EMPTY_CDROM));
            LOGGER.info("Ejected the ISO from {} of {}", drive, cmd.getVmName());
            if (isos != null) {
                isos.release((TemplateObjectTO) disk.getData());
            }
            return new Answer(cmd, true, "Ejected the ISO from " + drive);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not detach an ISO from {}: {}", node, cmd.getVmName(), e.getMessage());
            return new Answer(cmd, false, e.getMessage());
        }
    }

    /** Attach: an ISO goes into a CD-ROM drive, a data volume becomes a disk drive; anything else is not supported. */
    Answer attach(AttachCommand cmd) {
        DiskTO disk = cmd.getDisk();
        if (disk != null && disk.getType() == Volume.Type.DATADISK && disk.getData() instanceof VolumeObjectTO) {
            return attachDataVolume(cmd, disk, (VolumeObjectTO) disk.getData());
        }
        return attachIso(cmd);
    }

    /** Detach: the counterpart of {@link #attach}. */
    Answer detach(DettachCommand cmd) {
        DiskTO disk = cmd.getDisk();
        if (disk != null && disk.getType() == Volume.Type.DATADISK && disk.getData() instanceof VolumeObjectTO) {
            return detachDataVolume(cmd, disk, (VolumeObjectTO) disk.getData());
        }
        return detachIso(cmd);
    }

    /**
     * The VM was created on whichever node got the volume command; a stopped VM on shared storage only moves its configuration. For a VM under Proxmox
     * HA the task only queues the move, so the node is waited for.
     */
    private void moveStoppedVmHere(ProxmoxApiClient client, String vmName, long vmid, String fromNode) {
        LOGGER.info("Moving Proxmox VM {} ({}) from node {} to {} to start it there", vmid, vmName, fromNode, node);
        try {
            waitFor(client, client.migrateVm(fromNode, vmid, node));
            waitForVm(client, vmid, null, "move to node " + node, taskTimeoutSeconds.getAsInt(), l -> l != null && node.equals(l.getNode()));
        } catch (ProxmoxApiException e) {
            throw new ProxmoxApiException(String.format("Proxmox could not move the stopped VM %s (%s) from node %s to node %s, where CloudStack starts it: %s",
                    vmName, vmid, fromNode, node, e.getMessage()), e);
        }
    }

    /** A data volume the VM has from an earlier start but the command does not list must not stay, and a CD-ROM drive that is not listed must not keep its disc. */
    private void removeDetachedDrives(Map<String, String> options, Map<String, String> current, Map<String, String> dataDrives, Map<String, String> cdroms,
            String rootDrive) {
        for (Map.Entry<String, String> existing : current.entrySet()) {
            if (existing.getKey().matches("(scsi|virtio|sata)\\d+") && ProxmoxVmConfig.isHolderVolume(existing.getValue())
                    && !dataDrives.containsKey(existing.getKey()) && !existing.getKey().equals(rootDrive)) {
                addDelete(options, existing.getKey());
            }
        }
        for (Map.Entry<String, String> existing : current.entrySet()) {
            if (Arrays.asList(ProxmoxVmConfig.CDROM_DRIVES).contains(existing.getKey()) && ProxmoxVmConfig.isCdrom(existing.getValue())
                    && !cdroms.containsKey(existing.getKey())) {
                options.put(existing.getKey(), ProxmoxVmConfig.EMPTY_CDROM);
            }
        }
    }

    /**
     * Sets the drive of the volume's slot to the volume. For a running VM the drive must really appear in the running configuration: a controller that
     * cannot hot-plug (SATA) only keeps the change pending, which is taken back again so that the VM and CloudStack agree. A volume that another
     * instance still has (a live move made it that instance's disk, and detaching it from a stopped instance sends no command) goes back to the holder
     * first, or destroying that instance would destroy the volume.
     */
    private Answer attachDataVolume(AttachCommand cmd, DiskTO disk, VolumeObjectTO volume) {
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new AttachAnswer("Proxmox has no VM " + cmd.getVmName());
            }
            String drive = ProxmoxVmConfig.dataDrive(disk.getDiskSeq(), cmd.getControllerInfo());
            String wanted = resolveVolumeId(client, volume);
            Long owner = ownerVm(wanted);
            if (owner != null && owner != location.getVmid() && isHolderAccount(volume.getAccountId())) {
                ProxmoxApiClient.VmLocation ownerLocation = client.findVm(owner);
                if (ownerLocation != null) {
                    wanted = giveBackToHolder(client, ownerLocation, wanted, volume.getAccountId(), true);
                }
            }
            String existing = client.getVmConfig(location.getNode(), location.getVmid()).get(drive);
            if (existing != null) {
                if (wanted.equals(StringUtils.substringBefore(existing, ","))) {
                    return new AttachAnswer(disk);
                }
                return new AttachAnswer("The drive " + drive + " of " + cmd.getVmName() + " already holds another disk");
            }
            String value = wanted + ProxmoxVmConfig.driveOptions(volume);
            client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap(drive, value));
            if (location.isRunning() && client.getRunningVmConfig(location.getNode(), location.getVmid()).get(drive) == null) {
                client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap("revert", drive));
                return new AttachAnswer(String.format("Proxmox cannot add the drive %s to the running VM %s (the %s controller is not hot-pluggable): stop the instance, "
                        + "attach the volume while it is stopped and start it again (the drive is made when it starts), or use the scsi or virtio controller",
                        drive, cmd.getVmName(), ProxmoxVmConfig.controllerOf(drive)));
            }
            LOGGER.info("Attached {} to {} as {}", volume.getPath(), cmd.getVmName(), drive);
            return new AttachAnswer(disk);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not attach {} to {}: {}", node, volume.getPath(), cmd.getVmName(), e.getMessage());
            return new AttachAnswer(e.getMessage());
        }
    }

    /**
     * Removes the drive that holds the volume. The image stays where it is, and Proxmox leaves no "unused" entry for a disk the VM does not own. When the
     * instance owns the disk (a live move made it so), it goes back to the holder and the answer tells CloudStack the new path with an alias, so that a
     * detach repeated after a failure (CloudStack still has the old path) finds the volume; the alias is dropped again once the answer carries the new path.
     */
    private Answer detachDataVolume(DettachCommand cmd, DiskTO disk, VolumeObjectTO volume) {
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new DettachAnswer(disk);
            }
            String resolved = resolveVolumeId(client, volume);
            String drive = ProxmoxVmConfig.driveHoldingVolume(client.getVmConfig(location.getNode(), location.getVmid()), resolved);
            if (drive == null) {
                return new DettachAnswer(disk);
            }
            client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap("delete", drive));
            if (location.isRunning() && client.getRunningVmConfig(location.getNode(), location.getVmid()).get(drive) != null) {
                client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap("revert", drive));
                return new DettachAnswer(String.format("Proxmox cannot remove the drive %s from the running VM %s (the %s controller is not hot-pluggable): stop the instance first",
                        drive, cmd.getVmName(), ProxmoxVmConfig.controllerOf(drive)));
            }
            LOGGER.info("Detached {} from {} ({})", volume.getPath(), cmd.getVmName(), drive);
            DettachAnswer answer = new DettachAnswer(disk);
            Long owner = ownerVm(resolved);
            if (owner != null && owner == location.getVmid() && isHolderAccount(volume.getAccountId())) {
                String back = giveBackToHolder(client, location, resolved, volume.getAccountId(), true);
                answer.setContextParam("volumePath", StringUtils.substringAfter(back, ":"));
                forgetOldVolumeAlias(client, volume.getAccountId(), resolved);
                forgetOldVolumeAlias(client, volume.getAccountId(), volumeId(volume));
            }
            return answer;
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not detach {} from {}: {}", node, volume.getPath(), cmd.getVmName(), e.getMessage());
            return new DettachAnswer(e.getMessage());
        }
    }


    /** The VM that owns the disk of a volume id, or null when a holder VM (a data volume as the plugin makes it) or nobody does. */
    private static Long ownerVm(String volumeId) {
        Long vmid = ProxmoxVmConfig.vmIdOfVolumePath(volumeId);
        return vmid == null || ProxmoxVmConfig.isReservedVmId(vmid) ? null : vmid;
    }

    /**
     * Gives a disk that the instance owns to the account's holder VM: the drive that holds it (if it is still on one) is removed, which makes it an
     * "unusedN" entry of the instance (lab M5), and Proxmox hands that entry to the holder (lab M6). The holder is moved to the node of the instance first.
     * With {@code withAlias} the old id is recorded, because CloudStack is not told the new path. Returns the new volume id.
     */
    private String giveBackToHolder(ProxmoxApiClient client, ProxmoxApiClient.VmLocation owner, String volumeId, long accountId, boolean withAlias) {
        ProxmoxHolderVms holders = new ProxmoxHolderVms(client, taskTimeoutSeconds);
        return holders.withLock(ProxmoxVmConfig.holderVmId(accountId), () -> {
            ProxmoxApiClient.VmLocation holder = holders.ensureHolder(accountId, owner.getNode());
            Map<String, String> config = client.getVmConfig(owner.getNode(), owner.getVmid());
            String entry = ProxmoxHolderVms.entryOf(config, volumeId);
            if (entry == null) {
                String drive = ProxmoxVmConfig.driveHoldingVolume(config, volumeId);
                if (drive == null) {
                    throw new ProxmoxApiException("Proxmox VM " + owner.getVmid() + " does not list the disk " + volumeId);
                }
                client.updateVmConfig(owner.getNode(), owner.getVmid(), Collections.singletonMap("delete", drive));
                entry = ProxmoxHolderVms.entryOf(client.getVmConfig(owner.getNode(), owner.getVmid()), volumeId);
                if (entry == null) {
                    throw new ProxmoxApiException("Proxmox removed " + drive + " of VM " + owner.getVmid() + " but did not keep " + volumeId + " as an unused disk");
                }
            }
            return withAlias ? holders.handBackWithAlias(holder, owner.getNode(), owner.getVmid(), entry, volumeId)
                    : holders.handBack(owner.getNode(), owner.getVmid(), entry, holder.getVmid());
        });
    }

    /**
     * At start: a data disk that the instance owns and that the command does not list was detached while the instance was stopped (CloudStack sends
     * no command then): it goes back to the holder, with an alias, as it would otherwise stay in the instance and go with it. The root disk may still be
     * on the drive it was moved from ({@code moveRootDisk}), so it is told by its volume id, not by its drive.
     */
    private void giveBackStaleDataDisks(ProxmoxApiClient client, ProxmoxApiClient.VmLocation location, VirtualMachineTO vm, String rootDrive,
            Map<String, String> dataDrives) {
        Long account = accountOfInstance(vm.getName());
        if (!isHolderAccount(account)) {
            return;
        }
        VolumeObjectTO rootVolume = rootVolume(vm);
        String rootId = rootVolume == null || StringUtils.isBlank(rootVolume.getPath()) || !(rootVolume.getDataStore() instanceof PrimaryDataStoreTO) ? null : volumeId(rootVolume);
        String rootPath = rootVolume == null ? null : rootVolume.getPath();
        for (Map.Entry<String, String> existing : new LinkedHashMap<>(client.getVmConfig(node, location.getVmid())).entrySet()) {
            String volumeId = ProxmoxVmConfig.shortVolumeId(ProxmoxHolderVms.volumeIdOf(existing.getValue()));
            if (existing.getKey().matches("(scsi|virtio|sata)\\d+") && !existing.getKey().equals(rootDrive) && volumeId != null
                    && !volumeId.equals(rootId) && !(rootId == null && rootPath != null && volumeId.endsWith(":" + rootPath))
                    && Long.valueOf(location.getVmid()).equals(ownerVm(volumeId)) && dataDrives.values().stream().noneMatch(value -> value.startsWith(volumeId))) {
                giveBackToHolder(client, location, volumeId, account, true);
            }
        }
    }

    /** Before an instance is destroyed: every disk on a drive that is not its root volume is a data volume that came to it by a live move. */
    private void giveBackDataDisks(ProxmoxApiClient client, ProxmoxApiClient.VmLocation location, VolumeObjectTO root) {
        if (!isHolderAccount(root.getAccountId())) {
            return;
        }
        for (Map.Entry<String, String> existing : new LinkedHashMap<>(client.getVmConfig(location.getNode(), location.getVmid())).entrySet()) {
            String volumeId = ProxmoxVmConfig.shortVolumeId(ProxmoxHolderVms.volumeIdOf(existing.getValue()));
            if (existing.getKey().matches("(scsi|virtio|sata)\\d+") && volumeId != null && Long.valueOf(location.getVmid()).equals(ownerVm(volumeId))
                    && !volumeId.equals(volumeId(root))) {
                giveBackToHolder(client, location, volumeId, root.getAccountId(), true);
            }
        }
    }

    /**
     * Before a data volume is deleted: an instance that still lists its disk (the volume was detached from a stopped instance, which sends no command)
     * must not keep an entry for it. Removing the entry removes the disk; a volume that no instance owns is not touched.
     */
    private void removeFromOwner(ProxmoxApiClient client, String volumeId) {
        Long owner = ownerVm(volumeId);
        ProxmoxApiClient.VmLocation location = owner == null ? null : client.findVm(owner);
        if (location == null) {
            return;
        }
        Map<String, String> config = client.getVmConfig(location.getNode(), location.getVmid());
        String drive = ProxmoxVmConfig.driveHoldingVolume(config, volumeId);
        if (drive != null) {
            if (location.isRunning() && client.getRunningVmConfig(location.getNode(), location.getVmid()).get(drive) != null) {
                throw new ProxmoxApiException("The volume " + volumeId + " is still on " + drive + " of the running VM " + owner);
            }
            client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap("delete", drive));
            config = client.getVmConfig(location.getNode(), location.getVmid());
        }
        String entry = ProxmoxHolderVms.entryOf(config, volumeId);
        if (entry != null) {
            client.updateVmConfig(location.getNode(), location.getVmid(), Collections.singletonMap("delete", entry));
            LOGGER.info("Removed {} of VM {} with the volume {}", entry, owner, volumeId);
        }
    }

    /** Drops the aliases of a volume whose new path CloudStack is being told. Best effort: a stale alias is harmless. */
    private void forgetOldVolumeAlias(ProxmoxApiClient client, long accountId, String oldVolumeId) {
        try {
            ProxmoxApiClient.VmLocation holder = client.findVm(ProxmoxVmConfig.holderVmId(accountId));
            if (holder != null) {
                new ProxmoxHolderVms(client, taskTimeoutSeconds).forgetAliases(holder, oldVolumeId);
            }
        } catch (ProxmoxApiException e) {
            LOGGER.warn("The alias of {} stays on the holder VM of account {}: {}", oldVolumeId, accountId, e.getMessage());
        }
    }

    /** The old disk is gone after a move: the holder VM's entry for it (adopted by a copy, step 2) and its aliases go too. Best effort. */
    private void forgetOldVolume(ProxmoxApiClient client, long accountId, String oldVolumeId) {
        try {
            ProxmoxApiClient.VmLocation holder = client.findVm(ProxmoxVmConfig.holderVmId(accountId));
            if (holder != null) {
                ProxmoxHolderVms holders = new ProxmoxHolderVms(client, taskTimeoutSeconds);
                holders.dropDanglingEntry(holder, oldVolumeId);
                holders.forgetAliases(holder, oldVolumeId);
            }
        } catch (ProxmoxApiException e) {
            LOGGER.warn("The holder VM of account {} may still list {}: {}", accountId, oldVolumeId, e.getMessage());
        }
    }

    /**
     * The live move of an attached volume (CloudStack's "migrate volume" of a volume whose instance runs): Proxmox copies the disk while the VM runs and
     * switches the drive (move_disk, lab M1). The answer carries the new path, which is "&lt;vmid&gt;/vm-&lt;vmid&gt;-disk-&lt;n&gt;.qcow2" because the VM owns the copy;
     * a data volume goes back to the holder when it is detached ({@link #detachDataVolume}). A volume that was handed to the holder with an alias keeps
     * the path CloudStack has, and the alias comes first (see {@code resolveVolumeId}). The command names no source pool and Proxmox numbers disks per
     * storage, so a root and a data volume can share a path: they are told apart by type. A data volume whose path names the account's holder keeps that
     * path: after the move Proxmox names the disk after the instance, and a path that names an instance is wrong as soon as the instance is gone (its id
     * can be given to another VM). The alias map says where the disk is now, under the new pool, and goes on saying it when the disk is handed back.
     */
    Answer migrateVolume(MigrateVolumeCommand cmd) {
        try {
            ProxmoxApiClient client = clients.get();
            if (StringUtils.isBlank(cmd.getAttachedVmName()) || cmd.getPool() == null) {
                return new MigrateVolumeAnswer(cmd, false, "Proxmox moves a volume with MigrateVolumeCommand only while an instance uses it; a detached volume is copied", null);
            }
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getAttachedVmName());
            if (location == null) {
                return new MigrateVolumeAnswer(cmd, false, "Proxmox has no VM " + cmd.getAttachedVmName(), null);
            }
            Map<String, String> config = client.getVmConfig(location.getNode(), location.getVmid());
            Long account = accountOfInstance(cmd.getAttachedVmName());
            String resolved = isHolderAccount(account) ? new ProxmoxHolderVms(client, taskTimeoutSeconds).resolveByPath(account, cmd.getVolumePath()) : null;
            List<String> drives = ProxmoxVmConfig.drivesHolding(config, resolved == null ? cmd.getVolumePath() : StringUtils.substringAfter(resolved, ":"));
            if (drives.size() > 1) {
                boolean root = cmd.getVolumeType() == Volume.Type.ROOT;
                drives = drives.stream().filter(candidate -> root == Arrays.asList(ProxmoxVmConfig.ROOT_DRIVES).contains(candidate)).collect(Collectors.toList());
            }
            if (drives.size() != 1) {
                return new MigrateVolumeAnswer(cmd, false, drives.isEmpty() ? "The volume " + cmd.getVolumePath() + " is not on a drive of " + cmd.getAttachedVmName()
                        : "More than one drive of " + cmd.getAttachedVmName() + " holds " + cmd.getVolumePath() + " and the volume type does not tell them apart: " + drives, null);
            }
            String drive = drives.get(0);
            String destStorage = ProxmoxStorageNames.storageId(cmd.getPool().getUuid());
            String current = ProxmoxHolderVms.volumeIdOf(config.get(drive));
            if (current.startsWith(destStorage + ":")) {
                return new MigrateVolumeAnswer(cmd, false, "The volume " + cmd.getVolumePath() + " is on " + destStorage + " already", null);
            }
            boolean keepPath = cmd.getVolumeType() == Volume.Type.DATADISK && isHolderAccount(account) && ownerVm(cmd.getVolumePath()) == null
                    && ProxmoxVmConfig.vmIdOfVolumePath(cmd.getVolumePath()) != null;
            ProxmoxHolderVms holders = new ProxmoxHolderVms(client, taskTimeoutSeconds);
            ProxmoxApiClient.VmLocation holder = null;
            String stableId = destStorage + ":" + cmd.getVolumePath();
            if (keepPath) {
                holder = client.findVm(ProxmoxVmConfig.holderVmId(account));
                if (holder == null) {
                    holder = holders.ensureHolder(account, location.getNode());
                }
                holders.checkRoomForAlias(holder, stableId, destStorage + ":" + location.getVmid() + "/vm-" + location.getVmid() + "-disk-999.qcow2");
            }
            client.waitForTask(client.moveDisk(location.getNode(), location.getVmid(), drive, destStorage), migrationTimeoutSeconds.getAsInt());
            String moved = ProxmoxHolderVms.volumeIdOf(client.getVmConfig(location.getNode(), location.getVmid()).get(drive));
            if (moved == null || !moved.startsWith(destStorage + ":")) {
                return new MigrateVolumeAnswer(cmd, false, "Proxmox moved " + current + " but " + drive + " of " + cmd.getAttachedVmName() + " is not on " + destStorage, null);
            }
            LOGGER.info("Moved {} of {} from {} to {}", drive, cmd.getAttachedVmName(), current, moved);
            if (isHolderAccount(account)) {
                forgetOldVolume(client, account, current);
            }
            if (keepPath) {
                holders.recordAlias(holder, stableId, moved);
                return new MigrateVolumeAnswer(cmd, true, "Moved " + current + " to " + moved + ", the volume keeps its path " + cmd.getVolumePath(), cmd.getVolumePath());
            }
            return new MigrateVolumeAnswer(cmd, true, "Moved " + current + " to " + moved, StringUtils.substringAfter(moved, ":"));
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not move volume {}: {}", node, cmd.getVolumePath(), e.getMessage());
            return new MigrateVolumeAnswer(cmd, false, e.getMessage(), null);
        }
    }

    /**
     * Grows the disk that holds the volume. Proxmox resizes the disk of a VM (running or stopped) and has no resize for a disk that no VM uses, so a volume
     * that is not attached cannot be resized; a disk never shrinks, whatever CloudStack says.
     */
    Answer resize(ResizeVolumeCommand cmd) {
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = StringUtils.isBlank(cmd.getInstanceName()) ? null : client.findVmByName(cmd.getInstanceName());
            if (location == null) {
                return new ResizeVolumeAnswer(cmd, false, "Proxmox can only resize a disk that is attached to an instance: attach the volume first, then resize it");
            }
            Map<String, String> config = client.getVmConfig(location.getNode(), location.getVmid());
            String drive = cmd.getPool() == null ? ProxmoxVmConfig.driveHolding(config, cmd.getPath()) : ProxmoxVmConfig.driveHoldingVolume(config,
                    resolveVolumeId(client, ProxmoxStorageNames.storageId(cmd.getPool().getUuid()) + ":" + cmd.getPath(), accountOfInstance(cmd.getInstanceName())));
            if (drive == null) {
                return new ResizeVolumeAnswer(cmd, false, "The volume " + cmd.getPath() + " is not on a drive of " + cmd.getInstanceName());
            }
            long current = ProxmoxVmConfig.diskSizeBytes(config.get(drive));
            long wanted = (cmd.getNewSize() + GIB - 1) / GIB * GIB;
            if (wanted < current) {
                return new ResizeVolumeAnswer(cmd, false, "Proxmox cannot shrink a disk (" + current / GIB + " GiB now, " + wanted / GIB + " GiB asked)");
            }
            if (wanted > current) {
                waitFor(client, client.resizeDisk(location.getNode(), location.getVmid(), drive, (wanted / GIB) + "G"));
                LOGGER.info("Resized {} of {} from {} GiB to {} GiB", drive, cmd.getInstanceName(), current / GIB, wanted / GIB);
            }
            return new ResizeVolumeAnswer(cmd, true, "Resized " + drive + " to " + wanted / GIB + " GiB", wanted);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not resize {}: {}", node, cmd.getPath(), e.getMessage());
            return new ResizeVolumeAnswer(cmd, false, e.getMessage());
        }
    }

    /** The size and the used space of each volume (by path) in the pool, from the disk image; a volume that has no image is left out. */
    Answer volumeStats(GetVolumeStatsCommand cmd) {
        try {
            ProxmoxApiClient client = clients.get();
            String poolStorage = ProxmoxStorageNames.storageId(cmd.getPoolUuid());
            HashMap<String, VolumeStatsEntry> stats = new HashMap<>();
            for (String path : cmd.getVolumeUuids()) {
                ProxmoxApiClient.ImageInfo info = client.getImageInfo(node, poolStorage + ":" + path);
                if (info != null) {
                    stats.put(path, new VolumeStatsEntry(path, info.getUsed(), info.getSize()));
                }
            }
            return new GetVolumeStatsAnswer(cmd, "", stats);
        } catch (ProxmoxApiException e) {
            return new GetVolumeStatsAnswer(cmd, "Can't get volume stats: " + e.getMessage(), null);
        }
    }

    /**
     * On the destination, before core moves anything: checks that the VM can run here, so that a refusal changes nothing. Proxmox has no
     * per-VLAN object to create, so what must exist is the bridge of every NIC (VLAN-aware for a tagged one).
     */
    Answer prepareForMigration(PrepareForMigrationCommand cmd) {
        VirtualMachineTO vm = cmd.getVirtualMachine();
        if (cmd.isRollback()) {
            migrationMarks.remove(vm.getName());
            return new PrepareForMigrationAnswer(cmd);
        }
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.NodeInfo self = null;
            for (ProxmoxApiClient.NodeInfo info : client.getClusterNodes(null)) {
                if (node.equals(info.getName())) {
                    self = info;
                }
            }
            if (self == null || !self.isOnline()) {
                return new PrepareForMigrationAnswer(cmd, "Proxmox node " + node + " is not online");
            }
            ProxmoxApiClient.VmLocation location = client.findVmByName(vm.getName());
            if (location == null) {
                return new PrepareForMigrationAnswer(cmd, "Proxmox has no VM " + vm.getName());
            }
            if (node.equals(location.getNode())) {
                return new PrepareForMigrationAnswer(cmd, vm.getName() + " is already on Proxmox node " + node);
            }
            String missing = missingBridge(client, vm);
            if (missing != null) {
                return new PrepareForMigrationAnswer(cmd, missing);
            }
            String isoProblem = bindIsos(vm);
            if (isoProblem != null) {
                return new PrepareForMigrationAnswer(cmd, isoProblem);
            }
            List<String> problems = client.getMigrationProblems(location.getNode(), location.getVmid(), node);
            if (!problems.isEmpty()) {
                return new PrepareForMigrationAnswer(cmd, String.format("%s cannot move from node %s to %s: %s", vm.getName(), location.getNode(),
                        node, String.join("; ", problems)));
            }
            migrationMarks.put(vm.getName(), clock.getAsLong() + migrationTimeoutSeconds.getAsInt() * 1000L + MARK_MARGIN_MS);
            return new PrepareForMigrationAnswer(cmd);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not prepare for the migration of {}: {}", node, vm.getName(), e.getMessage());
            return new PrepareForMigrationAnswer(cmd, e.getMessage());
        }
    }

    /**
     * The ISOs of the VM are bound on this node before the VM moves here (the path is the same on every node), so the CD-ROMs keep reading after the
     * move. The reason one cannot be, or null.
     */
    private String bindIsos(VirtualMachineTO vm) {
        if (vm.getDisks() == null) {
            return null;
        }
        for (DiskTO disk : vm.getDisks()) {
            if (disk.getType() != Volume.Type.ISO || !(disk.getData() instanceof TemplateObjectTO) || StringUtils.isBlank(((TemplateObjectTO) disk.getData()).getPath())) {
                continue;
            }
            try {
                isoVolume((TemplateObjectTO) disk.getData());
            } catch (ProxmoxApiException e) {
                return String.format("%s cannot move to Proxmox node %s: %s", vm.getName(), node, e.getMessage());
            }
        }
        return null;
    }

    /**
     * Removes the ISO binds of this node that a VM configuration no longer names (an ISO detached while the VM was stopped, a VM that left or was deleted);
     * one that a VM of the node still names stays. Never fails the command.
     */
    private void releaseIsos(List<String> names) {
        ProxmoxIsos made = isos;
        if (made != null && !names.isEmpty()) {
            made.releaseFiles(names);
        }
    }

    /** The reason the VM's NICs cannot be attached on this node, or null. */
    private String missingBridge(ProxmoxApiClient client, VirtualMachineTO vm) {
        if (vm.getNics() == null) {
            return null;
        }
        List<ProxmoxApiClient.NodeBridge> bridges = client.listBridges(node);
        for (NicTO nic : vm.getNics()) {
            if (StringUtils.isBlank(nic.getName())) {
                continue;
            }
            ProxmoxApiClient.NodeBridge bridge = bridges.stream().filter(b -> b.getName().equals(nic.getName())).findFirst().orElse(null);
            if (bridge == null || !bridge.isActive()) {
                return String.format("Proxmox node %s has no active bridge %s for NIC %d of %s", node, nic.getName(), nic.getDeviceId(), vm.getName());
            }
            if (ProxmoxVmConfig.vlanTag(nic.getBroadcastUri()) != null && !bridge.isVlanAware()) {
                return String.format("Bridge %s on Proxmox node %s is not VLAN-aware, which NIC %d of %s needs", nic.getName(), node, nic.getDeviceId(),
                        vm.getName());
            }
        }
        return null;
    }

    /**
     * On the source: moves the running VM to the node that has the destination address, and answers when it really is there and running. For a VM under
     * Proxmox HA the task only queues the move, so the node is waited for.
     */
    Answer migrate(MigrateCommand cmd) {
        try {
            ProxmoxApiClient client = clients.get();
            String target = null;
            for (ProxmoxApiClient.NodeInfo info : client.getClusterNodes(null)) {
                if (cmd.getDestinationIp() != null && cmd.getDestinationIp().equals(info.getIp())) {
                    target = info.getName();
                }
            }
            if (target == null) {
                return new MigrateAnswer(cmd, false, cmd.getDestinationIp() + " is not a node of this Proxmox cluster", null);
            }
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new MigrateAnswer(cmd, false, "Proxmox has no VM " + cmd.getVmName(), null);
            }
            if (target.equals(location.getNode())) {
                return new MigrateAnswer(cmd, true, cmd.getVmName() + " is already on node " + target, null);
            }
            boolean wasRunning = location.isRunning();
            String finalTarget = target;
            int timeout = migrationTimeoutSeconds.getAsInt();
            List<String> isoBinds = node.equals(location.getNode()) ? ProxmoxIsos.boundNames(client.getVmConfig(location.getNode(), location.getVmid())) : new ArrayList<>();
            client.waitForTask(client.migrateRunningVm(location.getNode(), location.getVmid(), target), timeout);
            waitForVm(client, location.getVmid(), target, "move to node " + target, timeout,
                    l -> l != null && finalTarget.equals(l.getNode()) && (!wasRunning || l.isRunning()));
            LOGGER.info("Moved Proxmox VM {} ({}) from node {} to {}", location.getVmid(), cmd.getVmName(), location.getNode(), target);
            releaseIsos(isoBinds);
            return new MigrateAnswer(cmd, true, "Moved " + cmd.getVmName() + " to node " + target, null);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox could not migrate {}: {}", cmd.getVmName(), e.getMessage());
            return new MigrateAnswer(cmd, false, e.getMessage(), null);
        }
    }

    /** On the destination, after a migration: is the VM running here? The answer also ends the mark of PrepareForMigrationCommand. */
    Answer checkVirtualMachine(CheckVirtualMachineCommand cmd) {
        try {
            ProxmoxApiClient.VmLocation location = clients.get().findVmByName(cmd.getVmName());
            if (location != null && node.equals(location.getNode()) && location.isRunning()) {
                migrationMarks.remove(cmd.getVmName());
                return new CheckVirtualMachineAnswer(cmd, VirtualMachine.PowerState.PowerOn, null);
            }
            return new CheckVirtualMachineAnswer(cmd, VirtualMachine.PowerState.PowerOff, null);
        } catch (ProxmoxApiException e) {
            return new CheckVirtualMachineAnswer(cmd, e.getMessage());
        }
    }

    /**
     * A root volume is deleted by destroying its VM (which removes the disk it owns). Nothing is done for a template on the primary storage
     * (see deleteTemplate).
     */
    Answer delete(DeleteCommand cmd) {
        DataTO data = cmd.getData();
        try {
            if (data instanceof VolumeObjectTO) {
                return deleteVolume(cmd, (VolumeObjectTO) data);
            }
            if (data instanceof TemplateObjectTO) {
                return deleteTemplate(cmd, (TemplateObjectTO) data);
            }
            return Answer.createUnsupportedCommandAnswer(cmd);
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not complete {}: {}", node, cmd.getClass().getSimpleName(), e.getMessage());
            return new Answer(cmd, false, e.getMessage());
        }
    }

    /**
     * Destroys the VM that a root volume belongs to. The volume's type and path decide: the path of a data volume names a holder, which is not a VM, and
     * must never be taken for one. The snapshots of the data disks are in the disks' own files, which outlive the VM, so they are deleted first; the root
     * disk's go with it. The ISO binds are on the node of the VM, and this agent can only remove those of its own node: the others go with the sweep of
     * that node's next bind.
     */
    private Answer deleteVolume(DeleteCommand cmd, VolumeObjectTO volume) {
        Long vmid = ProxmoxVmConfig.vmIdOfVolumePath(volume.getPath());
        if (volume.getVolumeType() == Volume.Type.DATADISK || (vmid != null && ProxmoxVmConfig.isReservedVmId(vmid))) {
            return deleteDataVolume(cmd, volume);
        }
        if (vmid == null) {
            return new Answer(cmd, true, "Volume " + volume.getPath() + " does not belong to a Proxmox VM, nothing to delete");
        }
        ProxmoxApiClient client = clients.get();
        ProxmoxApiClient.VmLocation location = client.findVm(vmid);
        if (location == null) {
            return new Answer(cmd, true, "Proxmox VM " + vmid + " is already gone");
        }
        if (location.isRunning()) {
            waitFor(client, client.stopVm(location.getNode(), vmid));
            waitForVm(client, vmid, location.getNode(), "stop", taskTimeoutSeconds.getAsInt(), ProxmoxVmHandler::isStopped);
        }
        new ProxmoxVmSnapshots(clients, taskTimeoutSeconds).deleteAll(client, location);
        giveBackDataDisks(client, location, volume);
        List<String> isoBinds = node.equals(location.getNode()) ? ProxmoxIsos.boundNames(client.getVmConfig(location.getNode(), vmid)) : new ArrayList<>();
        waitFor(client, client.destroyVm(location.getNode(), vmid));
        LOGGER.info("Destroyed Proxmox VM {} with its disk", vmid);
        releaseIsos(isoBinds);
        return new Answer(cmd, true, "Destroyed Proxmox VM " + vmid);
    }

    /**
     * Deletes the disk image of a data volume. CloudStack deletes only volumes that are detached; Proxmox itself would delete an image that a VM still
     * refers to, so nothing here relies on it. An image that is gone already is a success. A volume that the account's holder VM lists (it was moved or
     * handed over) goes with its entry, which leaves no dangling one; a volume that was renamed without core hearing of it is found through the alias map.
     */
    private Answer deleteDataVolume(DeleteCommand cmd, VolumeObjectTO volume) {
        String requested = volumeId(volume);
        String volumeId = requested;
        ProxmoxApiClient client = clients.get();
        ProxmoxHolderVms holders = new ProxmoxHolderVms(client, taskTimeoutSeconds);
        ProxmoxApiClient.VmLocation holder = isHolderAccount(volume.getAccountId()) ? client.findVm(ProxmoxVmConfig.holderVmId(volume.getAccountId())) : null;
        if (holder != null) {
            volumeId = holders.resolve(holder, requested);
        }
        removeFromOwner(client, volumeId);
        if (holder != null) {
            holders.deleteListed(holder, volumeId);
        }
        try {
            if (client.getImageInfo(node, volumeId) == null) {
                return new Answer(cmd, true, "Proxmox has no disk image " + volumeId + ", nothing to delete");
            }
            waitFor(client, client.deleteImage(node, volumeId));
            LOGGER.info("Deleted Proxmox data volume {}", volumeId);
            return new Answer(cmd, true, "Deleted " + volumeId);
        } finally {
            if (holder != null) {
                try {
                    holders.forgetAliases(holder, volumeId);
                    if (!requested.equals(volumeId)) {
                        holders.forgetAliases(holder, requested);
                    }
                } catch (ProxmoxApiException e) {
                    LOGGER.warn("The aliases of {} stay on the holder VM {}: {}", volumeId, holder.getVmid(), e.getMessage());
                }
            }
        }
    }

    /**
     * The storage entry of a template is shared by all templates of the same account folder, so it is not removed with one template;
     * it is a small read-only entry and an administrator can remove it when no template of that folder is used any more.
     */
    private Answer deleteTemplate(DeleteCommand cmd, TemplateObjectTO template) {
        return new Answer(cmd, true, "Nothing to remove for the template " + template.getPath() + ": its Proxmox storage entry is shared and is kept");
    }

    /**
     * Opens a console on the node that holds the VM and answers with what the console proxy needs: the websocket URL, the header that proves
     * the API token (the ticket is bound to it, so the websocket must use the same token), and the VNC password for the viewer. Everything
     * is good for seconds and one connection, so nothing is kept. The node that gets this call opens the listener, so the call goes to the node whose
     * address the websocket will use.
     */
    Answer console(GetVmWebsocketConsoleCommand cmd) {
        try {
            ProxmoxApiClient client = clients.get();
            ProxmoxApiClient.VmLocation location = client.findVmByName(cmd.getVmName());
            if (location == null) {
                return new GetVmWebsocketConsoleAnswer(cmd, "Proxmox has no VM " + cmd.getVmName());
            }
            if (!location.isRunning()) {
                return new GetVmWebsocketConsoleAnswer(cmd, cmd.getVmName() + " is not running, so it has no console");
            }
            String address = addressOf(client, location.getNode());
            if (address == null) {
                return new GetVmWebsocketConsoleAnswer(cmd, "No address is known for Proxmox node " + location.getNode());
            }
            ProxmoxApiClient.ConsoleSession session = client.atEndpoint(String.format("https://%s:%d", address, apiPort))
                    .openConsole(location.getNode(), location.getVmid());
            if (StringUtils.isBlank(session.getPassword())) {
                return new GetVmWebsocketConsoleAnswer(cmd, "Proxmox returned no VNC password for " + cmd.getVmName());
            }
            String url = String.format("wss://%s:%d/api2/json/nodes/%s/qemu/%d/vncwebsocket?port=%d&vncticket=%s", address, apiPort,
                    location.getNode(), location.getVmid(), session.getPort(), URLEncoder.encode(session.getTicket(), StandardCharsets.UTF_8));
            return new GetVmWebsocketConsoleAnswer(cmd, url, authorization.get(), session.getPassword());
        } catch (ProxmoxApiException e) {
            LOGGER.error("Proxmox node {} could not open a console for {}: {}", node, cmd.getVmName(), e.getMessage());
            return new GetVmWebsocketConsoleAnswer(cmd, e.getMessage());
        }
    }

    /** The address of a node: this one's, or another node's as the cluster reports it. */
    private String addressOf(ProxmoxApiClient client, String nodeName) {
        if (node.equals(nodeName) && StringUtils.isNotBlank(nodeAddress)) {
            return nodeAddress;
        }
        for (ProxmoxApiClient.NodeInfo info : client.getClusterNodes(null)) {
            if (nodeName.equals(info.getName()) && StringUtils.isNotBlank(info.getIp())) {
                return info.getIp();
            }
        }
        return null;
    }
}
