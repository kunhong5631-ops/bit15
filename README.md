Create a .env file with the following:

KAL_API_KEY

KAL_PRIVATE_KEY_PATH

Source .env

Remove all instances of

    @Value("${api.coinMarketCapUrlKey}")
    private String cmcApiKey;

in WebClientConfig

You can modify the following fields in the application.properties file

Fetches bitcoin price every 1,16,31,46,1 interval to avoid baseline price not populated

<schedule.cron.on-the-quarter=0 1,16,31,46 * * * *>

Intervals to run the yolo function, currently runs at 14:07, 14:14, 14:21 to 14:56

<schedule.cron.yolo=7/7 14,29,44,59 * * * *>

Only run the yolo function if the baseline price to the current price only differs by the yoloPriceRange

<strat.yoloPriceRange=20>

Only run yolo function if the multiplier is greater the yoloMultiplier

<strat.yoloMultiplier=20>

The maximum price to buy in the yolo function

<strat.yoloPriceToSpend=3>

