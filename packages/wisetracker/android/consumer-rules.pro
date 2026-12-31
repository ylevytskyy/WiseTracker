# WorkManager (stationary watchdog) opens its Room database through the generated
# WorkDatabase_Impl no-argument constructor, found by reflection. Room 2.6.1's own rule
# keeps the class but not its constructor under R8 full mode, so release builds crash
# on launch with NoSuchMethodException: WorkDatabase_Impl.<init>.
-keep class * extends androidx.room.RoomDatabase { <init>(); }
