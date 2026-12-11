/**
 * [BoxLang]
 *
 * Copyright [2023] [Ortus Solutions, Corp]
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ortus.boxlang.modules.mail.schedulers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.apache.commons.mail2.jakarta.Email;

import ortus.boxlang.modules.mail.util.MailEvents;
import ortus.boxlang.modules.mail.util.MailKeys;
import ortus.boxlang.modules.mail.util.MailUtil;
import ortus.boxlang.runtime.BoxRuntime;
import ortus.boxlang.runtime.async.tasks.BaseScheduler;
import ortus.boxlang.runtime.async.tasks.ScheduledTask;
import ortus.boxlang.runtime.cache.providers.ICacheProvider;
import ortus.boxlang.runtime.dynamic.casters.BooleanCaster;
import ortus.boxlang.runtime.dynamic.casters.DoubleCaster;
import ortus.boxlang.runtime.dynamic.casters.IntegerCaster;
import ortus.boxlang.runtime.dynamic.casters.LongCaster;
import ortus.boxlang.runtime.dynamic.casters.StructCaster;
import ortus.boxlang.runtime.logging.BoxLangLogger;
import ortus.boxlang.runtime.scopes.Key;
import ortus.boxlang.runtime.types.Array;
import ortus.boxlang.runtime.types.IStruct;
import ortus.boxlang.runtime.types.Struct;

public class SpoolScheduler extends BaseScheduler {

	static final Key					spoolCache				= MailKeys.mailUnsent;
	static final Key					bounceCache				= MailKeys.mailBounced;

	static final double					minuteToMilisMulitplier	= 60000d;

	/**
	 * The file extension used by the BoxLang {@code fileSystemStore} object store for
	 * its on-disk cache files. Must be kept in sync with {@code FileSystemStore.FILE_EXTENSION}.
	 */
	static final String					cacheFileExtension		= ".cache";

	/**
	 * Subdirectory of the bounce directory where raw spool files that could not be
	 * read are preserved for forensic inspection / manual replay.
	 */
	static final String					unreadableDirectory		= "unreadable";

	private static final BoxRuntime		runtime					= BoxRuntime.getInstance();
	private static final IStruct		moduleSettings			= runtime.getModuleService().getModuleSettings( MailKeys._MODULE_NAME );

	private static final Boolean		logEnabled				= BooleanCaster.cast( moduleSettings.get( MailKeys.logEnabled ) );
	private static final BoxLangLogger	logger					= runtime.getLoggingService().getLogger( "MailSpool" );

	/**
	 * Default constructor
	 */
	public SpoolScheduler() {
		super( "SpoolScheduler" );
	}

	/**
	 * Declare the tasks for this scheduler
	 */
	@Override
	public void configure() {
		if ( !runtime.getCacheService().hasCache( spoolCache ) ) {
			runtime.getCacheService().createCache(
			    spoolCache,
			    Key.boxCacheProvider,
			    Struct.of(
			        Key.objectStore, MailKeys.fileSystemStore.getName(),
			        Key.directory, moduleSettings.getAsString( MailKeys.spoolDirectory ),
			        Key.defaultTimeout, IntegerCaster.cast( moduleSettings.get( MailKeys.spoolTimeout ) ),
			        Key.useLastAccessTimeouts, false,
			        Key.evictCount, 0
			    )
			);
		}

		if ( !runtime.getCacheService().hasCache( bounceCache ) ) {
			runtime.getCacheService().createCache(
			    bounceCache,
			    Key.boxCacheProvider,
			    Struct.of(
			        Key.objectStore, MailKeys.fileSystemStore.getName(),
			        Key.directory, moduleSettings.getAsString( MailKeys.bounceDirectory ),
			        Key.defaultTimeout, IntegerCaster.cast( moduleSettings.get( MailKeys.bounceTimeout ) ),
			        Key.useLastAccessTimeouts, false,
			        Key.evictCount, 0
			    )
			);
		}

		long	spoolIntervalMillis		= LongCaster.cast( DoubleCaster.cast( moduleSettings.get( MailKeys.spoolInterval ) ) * minuteToMilisMulitplier );
		long	spoolStartDelayMillis	= LongCaster
		    .cast( DoubleCaster.cast( moduleSettings.get( MailKeys.spoolStartDelayMinutes ) ) * minuteToMilisMulitplier );

		task( "SpoolTask" )
		    .call( SpoolScheduler::processSpool )
		    .delay( spoolStartDelayMillis, TimeUnit.MILLISECONDS )
		    .every( spoolIntervalMillis, TimeUnit.MILLISECONDS )
		    .setNoOverlaps( true )
		    .onFailure( SpoolScheduler::onSpoolFailure )
		    .onSuccess( SpoolScheduler::onSpoolProcessed );

	}

	/**
	 * Processess the spool according to the settings
	 *
	 * @return
	 */
	public static IStruct processSpool() {
		IStruct			result	= Struct.of(
		    MailKeys.messages, new Array(),
		    MailKeys.processed, 0,
		    MailKeys.failures, 0
		);

		long			started	= System.nanoTime();
		ICacheProvider	cache	= runtime.getCacheService().getCache( spoolCache );
		ICacheProvider	bounced	= runtime.getCacheService().getCache( bounceCache );

		// Snapshot the keys before iterating so that moving/clearing files during this
		// cycle does not race the underlying Files.walk enumeration stream.
		List<String>	keys	= cache.getKeysStream().collect( Collectors.toList() );

		for ( String key : keys ) {
			try {
				var attempt = cache.get( key );
				if ( attempt.isPresent() ) {
					processEntry( key, attempt.get(), cache, bounced, result );
				} else {
					// If the file still exists, it is unreadable
					// and must be moved out of the spool; otherwise, it was cleared elsewhere.
					Path source = Path.of( moduleSettings.getAsString( MailKeys.spoolDirectory ), key + cacheFileExtension );
					if ( Files.exists( source ) ) {
						bounceUnreadableEntry( key, "cache entry could not be deserialized", cache, result );
					} else {
						logger.warn( String.format(
						    "Spool entry [%s] was enumerated but could not be retrieved from the cache. It may have been cleared by another process.",
						    key
						) );
					}
				}
			} catch ( Exception e ) {
				// A corrupt entry (or any read failure) must not abort the drain of the
				// remaining entries. Preserve it and continue.
				bounceUnreadableEntry( key, "deserialization failed: " + e.getMessage(), cache, result );
			}
		}

		if ( !keys.isEmpty() ) {
			final long elapsed = System.nanoTime() - started;
			MailEvents.announce( MailEvents.ON_SPOOL_RUN, () -> Struct.of(
			    "processed", result.getAsInteger( MailKeys.processed ),
			    "failures", result.getAsInteger( MailKeys.failures ),
			    "remaining", cache.getSize(),
			    "ms", elapsed / 1_000_000L,
			    "durationNanos", elapsed
			) );
		}

		return result;

	}

	/**
	 * Sends a spooled message and clears it from the spool (or bounces it on failure).
	 *
	 * @param key     the spool cache key
	 * @param value   the deserialized spool entry data
	 * @param cache   the spool cache provider
	 * @param bounced the bounce cache provider
	 * @param result  the processing result struct to update
	 */
	private static void processEntry( String key, Object value, ICacheProvider cache, ICacheProvider bounced, IStruct result ) {
		IStruct entryData = StructCaster.cast( value );
		try {
			Email	message;
			IStruct	entryAttributes	= entryData.getAsStruct( Key.attributes );
			Array	mailServers		= entryData.getAsArray( MailKeys.mailServers );

			// Deserialize the email from cached data
			IStruct	messageData		= entryData.getAsStruct( Key.message );
			message = MailUtil.emailFromSerializableStruct( messageData );

			// Note: attachment cleanup for `remove=true` is handled at spool time in
			// MailUtil.spoolOrSend (the bytes are already captured in the spool entry),
			// so no file deletion is needed here.
			MailUtil.sendMessage( mailServers, entryAttributes, message, key, true );
			result.put( MailKeys.processed, result.getAsInteger( MailKeys.processed ) + 1 );
			if ( logEnabled ) {
				logger.debug( String.format(
				    "Message [%s] successfully sent",
				    key
				) );
			}
		} catch ( Exception e ) {
			result.put( MailKeys.failures, result.getAsInteger( MailKeys.failures ) + 1 );
			String exceptionMessage = String.format(
			    "An exception occurred while attempting to send an email with the identifier [%s]: %s, StackTrace: %s",
			    key,
			    e.getMessage(),
			    Arrays.toString( e.getStackTrace() )
			);

			result.getAsArray( MailKeys.messages )
			    .push(
			        exceptionMessage
			    );
			entryData.put( Key.exception, exceptionMessage );
			bounced.set( key, entryData );
			MailEvents.announce( MailEvents.ON_BOUNCE, () -> Struct.of(
			    "id", key,
			    "error", String.valueOf( e.getMessage() ),
			    "unreadable", false
			) );
			logger.error( String.format(
			    "Failed to send spooled message [%s]: %s",
			    key,
			    e.getMessage()
			) );

			logger.debug( exceptionMessage );
		} finally {
			cache.clear( key );
		}
	}

	/**
	 * Preserves a raw spool cache file that could not be read by moving it into a
	 * dedicated {@code unreadable} subdirectory of the bounce directory, and records
	 * it as a failure. This keeps the bytes for forensic inspection / manual replay
	 * while removing the key from the spool so it cannot strand on later cycles.
	 *
	 * @param key    the spool cache key (also the on-disk file name, without extension)
	 * @param reason the reason the entry could not be processed
	 * @param cache  the spool cache provider
	 * @param result the processing result struct to update
	 */
	private static void bounceUnreadableEntry( String key, String reason, ICacheProvider cache, IStruct result ) {
		result.put( MailKeys.failures, result.getAsInteger( MailKeys.failures ) + 1 );

		String exceptionMessage = String.format(
		    "An unreadable spool entry [%s] was moved to the bounce directory. Reason: %s",
		    key,
		    reason
		);
		result.getAsArray( MailKeys.messages ).push( exceptionMessage );

		MailEvents.announce( MailEvents.ON_BOUNCE, () -> Struct.of(
		    "id", key,
		    "error", reason,
		    "unreadable", true
		) );
		Path	source	= Path.of( moduleSettings.getAsString( MailKeys.spoolDirectory ), key + cacheFileExtension );
		Path	target	= Path.of( moduleSettings.getAsString( MailKeys.bounceDirectory ), unreadableDirectory, key + cacheFileExtension );

		try {
			Files.createDirectories( target.getParent() );
			Files.move( source, target, StandardCopyOption.REPLACE_EXISTING );
			logger.error( exceptionMessage );
		} catch ( IOException e ) {
			logger.error( String.format(
			    "Failed to move unreadable spool entry [%s] to the bounce directory. Reason: %s. Move error: %s",
			    key,
			    reason,
			    e.getMessage()
			) );
		} finally {
			// Remove the key from the spool cache regardless of the move result so it
			// cannot be retried (and stranded) forever.
			cache.clear( key );
		}
	}

	protected static void onSpoolProcessed( ScheduledTask task, Optional<?> outcome ) {
		IStruct result = StructCaster.cast( outcome.get() );
		if ( result != null && ( result.getAsInteger( MailKeys.processed ) > 0 || result.getAsInteger( MailKeys.failures ) > 0 ) ) {
			logger.info( String.format(
			    "Mail Spool processed. Successfully sent [%d] messages with [%d] failures. Please check the logs for additional details",
			    result.getAsInteger( MailKeys.processed ),
			    result.getAsInteger( MailKeys.failures )
			) );
		}
	}

	/**
	 * Called whenever the spool task fails
	 *
	 * @param task
	 * @param exception
	 */
	protected static void onSpoolFailure( ScheduledTask task, Throwable exception ) {
		logger.debug( "Spool Task failed: " + exception.getMessage() );
	}

	/**
	 * Called before the scheduler is going to be shutdown
	 */
	@Override
	public void onShutdown() {
		logger.debug( "Mail Spool Scheduler has been shutdown." );
	}

	/**
	 * Called after the scheduler has registered all schedules
	 */
	@Override
	public void onStartup() {
		logger.debug( "The Mail Spool Scheduler has been started" );
	}

	/**
	 * Called whenever ANY task fails
	 *
	 * @task The task that got executed
	 *
	 * @param task      the scheduled task
	 * @param exception The ColdFusion exception object
	 */
	@Override
	public void onAnyTaskError( ScheduledTask task, Exception exception ) {
		logger.error( "An error occurred while execute the spool task " + task.getName() + ". The messge received was: " + exception.getMessage() );
	}

	/**
	 * Called whenever ANY task succeeds
	 *
	 * @task The task that got executed
	 *
	 * @result The result (if any) that the task produced
	 */
	@Override
	public void onAnyTaskSuccess( ScheduledTask task, Optional<?> result ) {
		logger.debug( "Mail Spool scheduled task " + task.getName() + " successfully completed." );
	}

}
