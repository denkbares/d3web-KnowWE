/*
 * Copyright (C) 2025 denkbares GmbH, Germany
 *
 * This is free software; you can redistribute it and/or modify it under the
 * terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation; either version 3 of the License, or (at your option) any
 * later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this software; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA, or see the FSF
 * site: http://www.fsf.org.
 */

import {downloadFile} from "./utils.ts";

export async function createSnapshot(name: string) {
    KNOWWE.editCommons.showAjaxLoader();
    const response = await fetch(
        `action/CreateSnapshotAction?name=${name}`,
    );
    KNOWWE.editCommons.hideAjaxLoader();

    if (response.status !== 200) {
        const result = (await response.json()) as KnowWEError;
        throw new Error(result.message);
    }

    window.location.reload();
}


export async function deploySnapshot(
    name: string,
) {

    KNOWWE.editCommons.showAjaxLoader();

    let response = await fetch(
        `action/DeploySnapshotAction?deploy_file=${name}`,
    );

    KNOWWE.editCommons.hideAjaxLoader();

    if (response.status !== 200) {
        const result = (await response.json()) as KnowWEError;
        throw new Error(result.message);
    }

    window.location.reload();
}

export function downloadSnapshot(path: string) {
    // Let the browser download the file itself instead of fetching it into memory first: it streams the file to disk,
    // shows the progress and reports the download as failed if the transfer does not match the announced length.
    // The server names the file in its Content-Disposition header.
    const link = document.createElement("a");
    link.href = `action/DownloadFileAction?file=${encodeURIComponent(path)}&delete=false`;
    link.setAttribute("download", "");
    link.click();
}

export async function uploadSnapshot(
    file: any,
) {

    KNOWWE.editCommons.showAjaxLoader();

    const formData = new FormData();
    formData.append("file", file);
    const response = await fetch(`action/UploadSnapshotAction?X-XSRF-TOKEN=${Wiki.CsrfProtection}`, {
            method: "POST",
            body: formData,
        },
    );

    KNOWWE.editCommons.hideAjaxLoader();

    if (response.status !== 200) {
        const result = (await response.json()) as KnowWEError;
        throw new Error(result.message);
    }

}

export async function deleteSnapshot(
    path: string,
    name: string,
) {

    KNOWWE.editCommons.showAjaxLoader();
    try {
        // the download is the copy the user keeps, so the server only deletes the snapshot if it was sent completely
        const response = await fetch(
            `action/DownloadFileAction?file=${path}&delete=complete`,
        );

        if (response.status !== 200) {
            const result = (await response.json()) as KnowWEError;
            throw new Error(result.message);
        }

        // fails if the connection breaks during the transfer, in which case the snapshot remains on the server
        await downloadFile(await response.blob(), name + ".zip");
    } finally {
        KNOWWE.editCommons.hideAjaxLoader();
    }

    window.location.reload();
}
