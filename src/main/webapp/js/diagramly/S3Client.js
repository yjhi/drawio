/**
 * Copyright (c) 2026, draw.io AG
 */

/**
 * Client for files stored in an S3 bucket. The bucket is accessed via the
 * S3Servlet in the webapp (see src/main/server/java/com/mxgraph/online),
 * which adds the AWS Signature Version 4 to the requests. The public part of
 * the configuration is generated from the environment variables of the
 * server, see window.DRAWIO_S3_CONFIG.
 */
S3Client = function(ui)
{
	this.ui = ui;
	this.config = window.DRAWIO_S3_CONFIG || {};
	this.baseUrl = (this.config.baseUrl != null) ? this.config.baseUrl : 's3';
	this.extension = '.drawio';
};

/**
 * Returns true if the S3 storage is configured on the server.
 */
S3Client.prototype.isEnabled = function()
{
	return this.config.enabled === true;
};

/**
 * Returns the label of the storage.
 */
S3Client.prototype.getTitle = function()
{
	return (this.config.title != null) ? this.config.title : 'S3';
};

/**
 * Returns true if the storage is read-only.
 */
S3Client.prototype.isReadOnly = function()
{
	return this.config.readOnly === true;
};

/**
 * Returns the folder prefix of all files, which includes a trailing slash.
 */
S3Client.prototype.getFolderPrefix = function()
{
	var prefix = (this.config.prefix != null) ? this.config.prefix : '';

	if (prefix.length > 0 && !/\/$/.test(prefix))
	{
		prefix += '/';
	}

	return prefix;
};

/**
 * Returns the full key for the given folder and file name. The folder is
 * either '' or ends with a slash.
 */
S3Client.prototype.getKey = function(folderId, filename)
{
	var folder = (folderId != null && folderId.length > 0) ? folderId : this.getFolderPrefix();

	if (folder.length > 0 && !/\/$/.test(folder))
	{
		folder += '/';
	}

	return folder + filename;
};

/**
 * Returns the file name for the given key.
 */
S3Client.prototype.getName = function(key)
{
	return key.substring(key.lastIndexOf('/') + 1);
};

/**
 * Adds the current time to the given URL to bypass the browser cache.
 */
S3Client.prototype.withCacheBuster = function(url)
{
	return url + ((url.indexOf('?') > 0) ? '&' : '?') + 't=' + new Date().getTime();
};

/**
 * Creates an error for the given request.
 */
S3Client.prototype.createError = function(req)
{
	var message = null;

	try
	{
		var res = JSON.parse(req.getText());

		if (res != null && res.error != null)
		{
			message = res.error;
		}
	}
	catch (e)
	{
		// ignore
	}

	return {message: message || (mxResources.get('error') + ' (' + req.getStatus() + ')')};
};

/**
 * Lists the files in the bucket and passes the parsed JSON to success.
 */
S3Client.prototype.listFiles = function(prefix, success, error)
{
	var url = this.baseUrl + '/list?' +
		((prefix != null && prefix.length > 0) ? 'prefix=' + encodeURIComponent(prefix) + '&' : '') +
		't=' + new Date().getTime();
	var req = new mxXmlRequest(url, null, 'GET');

	req.send(mxUtils.bind(this, function(req)
	{
		if (req.getStatus() >= 200 && req.getStatus() <= 299)
		{
			try
			{
				success(JSON.parse(req.getText()));
			}
			catch (e)
			{
				if (error != null)
				{
					error(e);
				}
				else
				{
					this.ui.handleError(e);
				}
			}
		}
		else if (error != null)
		{
			error(this.createError(req));
		}
		else
		{
			this.ui.handleError(this.createError(req));
		}
	}), mxUtils.bind(this, function()
	{
		var err = {message: mxResources.get('error')};

		if (error != null)
		{
			error(err);
		}
		else
		{
			this.ui.handleError(err);
		}
	}));
};

/**
 * Calls success with true and the ETag if the file with the given key
 * exists, or with false if the file was not found.
 */
S3Client.prototype.checkExists = function(key, success, error, active)
{
	var url = this.withCacheBuster(this.baseUrl + '/file?key=' + encodeURIComponent(key));
	var req = new mxXmlRequest(url, null, 'HEAD');

	req.send(mxUtils.bind(this, function(req)
	{
		var status = req.getStatus();

		if (active != null && !active())
		{
			this.ui.spinner.stop();
		}
		else if (status >= 200 && status <= 299)
		{
			success(true, req.request.getResponseHeader('ETag'));
		}
		else if (status == 404)
		{
			success(false, null);
		}
		else if (error != null)
		{
			error(this.createError(req));
		}
		else
		{
			success(false, null);
		}
	}), mxUtils.bind(this, function()
	{
		if (error != null)
		{
			error({message: mxResources.get('error')});
		}
		else
		{
			success(false, null);
		}
	}));
};

/**
 * Loads the file with the given key and passes a S3File, or a S3Library if
 * asLibrary is true, to success.
 */
S3Client.prototype.getFile = function(key, success, error, asLibrary, checkExists)
{
	var name = this.getName(key);

	// Handles PNG files with embedded XML by creating a temporary file
	if (!checkExists && /\.png$/i.test(name))
	{
		this.ui.convertFile(this.withCacheBuster(this.baseUrl + '/file?key=' +
			encodeURIComponent(key)), name, null, this.extension, success, error);
	}
	else
	{
		var req = new mxXmlRequest(this.withCacheBuster(this.baseUrl + '/file?key=' +
			encodeURIComponent(key)), null, 'GET');

		req.send(mxUtils.bind(this, function(req)
		{
			if (req.getStatus() >= 200 && req.getStatus() <= 299)
			{
				success(this.createS3File(key, req.getText(),
					req.request.getResponseHeader('ETag'), asLibrary));
			}
			else if (error != null)
			{
				error(this.createError(req));
			}
			else
			{
				this.ui.handleError(this.createError(req));
			}
		}), mxUtils.bind(this, function()
		{
			var err = {message: mxResources.get('error')};

			if (error != null)
			{
				error(err);
			}
			else
			{
				this.ui.handleError(err);
			}
		}));
	}
};

/**
 * Creates a S3File for the given key.
 */
S3Client.prototype.createS3File = function(key, data, etag, asLibrary)
{
	return new S3File(this.ui, data, {key: key, name: this.getName(key),
		etag: etag, isNew: etag == null});
};

/**
 * Returns the library with the given key.
 */
S3Client.prototype.getLibrary = function(key, success, error)
{
	this.getFile(key, success, error, true);
};

/**
 * Creates the file with the given name and data. If overwrite is the ETag of
 * the version the user has confirmed to replace then the file is not asked
 * to be replaced again. The data is written when the file is saved the first
 * time (see App.fileCreated), except for libraries which are written here.
 */
S3Client.prototype.insertFile = function(filename, data, success, error, asLibrary,
	folderId, base64Encoded, overwrite, active)
{
	asLibrary = (asLibrary != null) ? asLibrary : false;

	var key = this.getKey(folderId, filename);
	var name = this.getName(key);

	this.checkExists(key, mxUtils.bind(this, function(exists, etag)
	{
		if (active != null && !active())
		{
			this.ui.spinner.stop();

			if (error != null)
			{
				error();
			}
		}
		else
		{
			var doInsert = mxUtils.bind(this, function()
			{
				// Libraries are written here since they are not stored in the
				// application, the data of files is written by fileCreated
				if (asLibrary)
				{
					this.putFile(key, data, base64Encoded, 'application/xml',
						mxUtils.bind(this, function(etag2)
					{
						success(this.createS3File(key, data, etag2, true));
					}), error);
				}
				else
				{
					success(new S3File(this.ui, data, {key: key, name: name,
						etag: (exists) ? etag : null, isNew: !exists}));
				}
			});

			if (exists && overwrite != null && etag == overwrite)
			{
				doInsert();
			}
			else if (exists)
			{
				var resume = this.ui.spinner.pause();

				this.ui.confirmOrCancel(mxResources.get('replaceIt', [name]),
					mxUtils.bind(this, function()
				{
					resume();
					doInsert();
				}), mxUtils.bind(this, function()
				{
					resume();

					if (error != null)
					{
						error();
					}
				}), mxResources.get('replace'), mxResources.get('cancel'));
			}
			else
			{
				doInsert();
			}
		}
	}), error);
};

/**
 * Writes the data of the given file and passes the new ETag to success.
 */
S3Client.prototype.saveFile = function(file, success, error, overwrite)
{
	var key = file.meta.key;
	var isPng = /\.png$/i.test(file.meta.name || key);

	var write = mxUtils.bind(this, function(data, mimeType, base64Encoded)
	{
		this.putFile(key, data, base64Encoded, mimeType, mxUtils.bind(this, function(etag)
		{
			delete file.meta.isNew;

			if (success != null)
			{
				success(etag);
			}
		}), error);
	});

	if (isPng && Editor.useCanvasForExport)
	{
		var p = this.ui.getPngFileProperties(this.ui.fileNode);

		this.ui.getEmbeddedPng(mxUtils.bind(this, function(data)
		{
			write(data, 'image/png', true);
		}), error, (this.ui.getCurrentFile() != file) ? file.getData() : null, p.scale, p.border);
	}
	else if (isPng)
	{
		write(Base64.encode(file.getData()), 'image/png', true);
	}
	else
	{
		write(file.getData(), 'application/xml', false);
	}
};

/**
 * Uploads the given data (a string, or base64 encoded binary data) and
 * passes the ETag of the new version to success.
 */
S3Client.prototype.putFile = function(key, data, base64Encoded, mimeType, success, error)
{
	var xhr = new XMLHttpRequest();
	xhr.open('PUT', this.baseUrl + '/file?key=' + encodeURIComponent(key), true);
	xhr.setRequestHeader('Content-Type', (mimeType != null) ? mimeType : 'application/octet-stream');

	xhr.onload = mxUtils.bind(this, function()
	{
		if (xhr.status >= 200 && xhr.status <= 299)
		{
			var etag = null;

			try
			{
				etag = JSON.parse(xhr.responseText).etag;
			}
			catch (e)
			{
				// ignore
			}

			success((etag != null) ? etag : xhr.getResponseHeader('ETag'));
		}
		else
		{
			var message = null;

			try
			{
				message = JSON.parse(xhr.responseText).error;
			}
			catch (e)
			{
				// ignore
			}

			if (error != null)
			{
				error({message: message || (mxResources.get('error') + ' (' + xhr.status + ')')});
			}
			else
			{
				this.ui.handleError({message: message});
			}
		}
	});

	xhr.onerror = mxUtils.bind(this, function()
	{
		if (error != null)
		{
			error({message: mxResources.get('error')});
		}
		else
		{
			this.ui.handleError({message: mxResources.get('error')});
		}
	});

	xhr.send(base64Encoded ? this.ui.base64ToBlob(data,
		(mimeType != null) ? mimeType : 'application/octet-stream') : (data != null) ? data : '');
};

/**
 * Deletes the file with the given key.
 */
S3Client.prototype.deleteFile = function(key, success, error)
{
	var req = new mxXmlRequest(this.baseUrl + '/file?key=' +
		encodeURIComponent(key), null, 'DELETE');

	req.send(mxUtils.bind(this, function(req)
	{
		if (req.getStatus() >= 200 && req.getStatus() <= 299)
		{
			success();
		}
		else if (error != null)
		{
			error(this.createError(req));
		}
		else
		{
			this.ui.handleError(this.createError(req));
		}
	}), mxUtils.bind(this, function()
	{
		if (error != null)
		{
			error({message: mxResources.get('error')});
		}
	}));
};

/**
 * The files are not stored in a folder tree, so the configured prefix is
 * used as the folder.
 */
S3Client.prototype.pickFolder = function(fn, direct)
{
	fn(this.getFolderPrefix(), true);
};

/**
 * Shows the file picker of the bucket.
 */
S3Client.prototype.pickFile = function(fn)
{
	fn = (fn != null) ? fn : mxUtils.bind(this, function(key)
	{
		this.ui.loadFile('B' + encodeURIComponent(key));
	});

	this.showFileDialog(fn);
};

/**
 * Picks a library using the file picker.
 */
S3Client.prototype.pickLibrary = function(fn)
{
	this.pickFile(fn);
};

/**
 * Shows a dialog with all files in the bucket.
 */
S3Client.prototype.showFileDialog = function(fn)
{
	var content = document.createElement('div');
	content.style.whiteSpace = 'nowrap';
	content.style.overflow = 'hidden';
	content.style.height = '100%';
	content.style.display = 'flex';
	content.style.flexDirection = 'column';

	var hd = document.createElement('h3');
	hd.style.flexShrink = '0';
	hd.style.marginBottom = '8px';
	mxUtils.write(hd, mxResources.get('selectFile') + ' (' + this.getTitle() + ')');
	content.appendChild(hd);

	var search = document.createElement('input');
	search.setAttribute('type', 'text');
	search.setAttribute('placeholder', mxResources.get('search') || 'Search');
	search.style.flexShrink = '0';
	search.style.boxSizing = 'border-box';
	search.style.width = '100%';
	search.style.marginBottom = '8px';
	search.style.padding = '4px';
	content.appendChild(search);

	var div = document.createElement('div');
	div.style.whiteSpace = 'nowrap';
	div.style.border = '1px solid lightgray';
	div.style.boxSizing = 'border-box';
	div.style.padding = '4px';
	div.style.overflow = 'auto';
	div.style.flexGrow = '1';
	div.style.height = '0';
	div.style.lineHeight = '1.2em';
	content.appendChild(div);
	Editor.keepFocusInList(div);

	var dialog = this.ui.showDialog(content, 460, 380, true, true);

	var filter = mxUtils.bind(this, function()
	{
		var value = search.value.toLowerCase();

		for (var i = 0; i < div.children.length; i++)
		{
			var child = div.children[i];
			child.style.display = (value.length == 0 ||
				(child.getAttribute('data-name') || '').toLowerCase().indexOf(value) >= 0) ?
				'' : 'none';
		}
	});

	var loadFiles = mxUtils.bind(this, function()
	{
		div.innerHTML = '';
		this.ui.spinner.spin(document.body, mxResources.get('loading'));

		this.listFiles(null, mxUtils.bind(this, function(res)
		{
			this.ui.spinner.stop();
			var files = (res != null && res.files != null) ? res.files : [];

			files.sort(function(a, b)
			{
				return (a.name || '').localeCompare(b.name || '');
			});

			if (files.length == 0)
			{
				var empty = document.createElement('div');
				empty.style.padding = '4px';
				mxUtils.write(empty, mxResources.get('noFiles') || 'No files');
				div.appendChild(empty);
			}
			else
			{
				for (var i = 0; i < files.length; i++)
				{
					var file = files[i];
					var link = document.createElement('a');
					link.style.display = 'block';
					link.style.cursor = 'pointer';
					link.style.padding = '4px';
					link.style.overflow = 'hidden';
					link.style.textOverflow = 'ellipsis';
					link.setAttribute('title', file.key);
					link.setAttribute('data-name', file.name);
					mxUtils.write(link, file.name);
					mxEvent.addListener(link, 'click', mxUtils.bind(this, function(key)
					{
						return function()
						{
							this.ui.hideDialog();
							fn(key);
						};
					}(file.key)));
					div.appendChild(link);
				}
			}

			filter();
		}), mxUtils.bind(this, function(err)
		{
			this.ui.spinner.stop();
			var message = document.createElement('div');
			message.style.padding = '4px';
			message.style.color = 'red';
			mxUtils.write(message, (err != null && err.message != null) ? err.message :
				mxResources.get('error'));
			div.appendChild(message);
		}));
	});

	mxEvent.addListener(search, 'input', filter);
	loadFiles();

	return dialog;
};
