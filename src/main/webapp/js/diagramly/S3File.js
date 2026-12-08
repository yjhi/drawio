/**
 * Copyright (c) 2026, draw.io AG
 */

/**
 * A file that is stored in an S3 bucket. The file is loaded and saved via
 * the S3Servlet in the webapp, eg. the credentials are never passed to the
 * browser.
 */
S3File = function(ui, data, meta)
{
	DrawioFile.call(this, ui, data);

	this.meta = meta;
	this.peer = this.ui.s3;
};

//Extends mxEventSource
mxUtils.extend(S3File, DrawioFile);

/**
 * Returns the ID of the file, which is the URI-encoded key.
 */
S3File.prototype.getId = function()
{
	return encodeURIComponent(this.meta.key);
};

/**
 * Returns the hash of the file, which is the URI-encoded B followed by the
 * key.
 */
S3File.prototype.getHash = function()
{
	return encodeURIComponent('B' + this.meta.key);
};

/**
 * Returns App.MODE_S3.
 */
S3File.prototype.getMode = function()
{
	return App.MODE_S3;
};

/**
 * Returns false to disable autosave for S3 files.
 */
S3File.prototype.isAutosave = function()
{
	return false;
};

/**
 * Returns the name of the file.
 */
S3File.prototype.getTitle = function()
{
	return this.meta.name;
};

/**
 * Returns false since the file is stored under a fixed key.
 */
S3File.prototype.isRenamable = function()
{
	return false;
};

/**
 * Returns null since the file is not accessible via a public URL.
 */
S3File.prototype.getFileUrl = function()
{
	return null;
};

/**
 * Returns null since folders cannot be opened in S3.
 */
S3File.prototype.getFolderUrl = function()
{
	return null;
};

/**
 * No public URL is available for the file.
 */
S3File.prototype.getPublicUrl = function(fn)
{
	fn(null);
};

/**
 * Loads the latest version of the file and passes it to success.
 */
S3File.prototype.getLatestVersion = function(success, error)
{
	this.peer.getFile(this.meta.key, success, error);
};

/**
 * Returns the metadata of the file.
 */
S3File.prototype.getDescriptor = function()
{
	return this.meta;
};

/**
 * Hook for subclassers to update the descriptor from given file.
 */
S3File.prototype.setDescriptor = function(desc)
{
	this.meta = desc;
};

/**
 * Returns the ETag from the given descriptor.
 */
S3File.prototype.getDescriptorEtag = function(desc)
{
	return desc.etag;
};

/**
 * Sets the ETag of the given descriptor.
 */
S3File.prototype.setDescriptorEtag = function(desc, etag)
{
	desc.etag = etag;
};

/**
 * Returns true if the given error is a conflict. S3 writes always use the
 * last writer wins approach.
 */
S3File.prototype.isConflict = function(err)
{
	return false;
};

/**
 * Saves the file under its current name.
 */
S3File.prototype.save = function(revision, success, error, unloading, overwrite)
{
	this.doSave(this.getTitle(), success, error, unloading, overwrite);
};

/**
 * Saves the file with the given name.
 */
S3File.prototype.saveAs = function(title, success, error)
{
	this.doSave(title, success, error);
};

/**
 * Updates the file data using the extension of the given title and saves
 * the file with the given title.
 */
S3File.prototype.doSave = function(title, success, error, unloading, overwrite)
{
	// Forces update of data for new extensions
	var prev = this.meta.name;
	this.meta.name = title;

	DrawioFile.prototype.save.apply(this, [null, mxUtils.bind(this, function()
	{
		this.meta.name = prev;
		this.saveFile(title, false, success, error, unloading, overwrite);
	}), error, unloading, overwrite]);
};

/**
 * Writes the data of the file. If the title has changed, the file is copied
 * to the new key which is then opened.
 */
S3File.prototype.saveFile = function(title, revision, success, error, unloading, overwrite)
{
	if (!this.isEditable())
	{
		if (success != null)
		{
			success();
		}
	}
	else if (!this.savingFile)
	{
		if (this.getTitle() == title)
		{
			try
			{
				this.beginSave();

				var savedEtag = this.getCurrentEtag();
				var savedData = this.data;

				this.peer.saveFile(this, mxUtils.bind(this, function(etag)
				{
					this.endSave();
					this.setDescriptorEtag(this.meta, etag);

					this.fileSaved(savedData, savedEtag, mxUtils.bind(this, function()
					{
						this.contentChanged();

						if (success != null)
						{
							success();
						}
					}), error);
				}), mxUtils.bind(this, function(err)
				{
					this.savingFile = false;

					if (error != null)
					{
						error(err);
					}
				}), overwrite);
			}
			catch (e)
			{
				this.savingFile = false;

				if (error != null)
				{
					error(e);
				}
				else
				{
					throw e;
				}
			}
		}
		else
		{
			this.beginSave();

			// Keeps the file in the same folder of the bucket
			var tokens = this.meta.key.split('/');
			tokens.pop();

			this.peer.insertFile(title, this.getData(), mxUtils.bind(this, function(file)
			{
				this.endSave();

				if (success != null)
				{
					success();
				}

				this.ui.fileLoaded(file);
			}), mxUtils.bind(this, function()
			{
				this.savingFile = false;

				if (error != null)
				{
					error();
				}
			}), true, (tokens.length > 0) ? tokens.join('/') + '/' : '');
		}
	}
	else if (error != null)
	{
		error({code: App.ERROR_BUSY});
	}
};
