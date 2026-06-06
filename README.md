Create a .env file with the following:

KAL_API_KEY

KAL_PRIVATE_KEY_PATH

CMC_API_KEY

Then run Source .env

Or use intelij and add the following enviromental variable to intelij's enviromental variable configuration 

<img width="461" height="162" alt="image" src="https://github.com/user-attachments/assets/71475530-8e9c-4df2-a57d-f3ee0d51b9dc" />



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

